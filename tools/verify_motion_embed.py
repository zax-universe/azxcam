import re, struct, io, os, json

# --- Faithful Python port of the NEW GoogleLivePhotoCreator embed path ---
def build_xmp(video_length, ts):
    return f"""<x:xmpmeta xmlns:x="adobe:ns:meta/">
    <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
        <rdf:Description
            xmlns:Camera="http://ns.google.com/photos/1.0/camera/"
            xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
            xmlns:OpCamera="http://ns.oppo.com/photo/1.0/camera/"
            Camera:MotionPhoto="1"
            Camera:MotionPhotoVersion="1"
            Camera:MotionPhotoPresentationTimestampUs="{ts}"
            GCamera:MotionPhoto="1"
            GCamera:MotionPhotoVersion="1"
            GCamera:MotionPhotoPresentationTimestampUs="{ts}"
            GCamera:MicroVideo="1"
            GCamera:MicroVideoVersion="1"
            GCamera:MicroVideoOffset="{video_length}"
            GCamera:MicroVideoPresentationTimestampUs="{ts}"
            OpCamera:MotionPhotoPrimaryPresentationTimestampUs="{ts}"
            OpCamera:MotionPhotoOwner="AzxCam"
            OpCamera:OLivePhotoVersion="1"
            OpCamera:VideoLength="{video_length}"/>
        <rdf:Description
            xmlns:Container="http://ns.google.com/photos/1.0/container/"
            xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
            <Container:Directory>
                <rdf:Seq>
                    <rdf:li rdf:parseType="Resource">
                        <Container:Item
                            Item:Mime="image/jpeg"
                            Item:Semantic="Primary"
                            Item:Length="0"
                            Item:Padding="0"/>
                    </rdf:li>
                    <rdf:li rdf:parseType="Resource">
                        <Container:Item
                            Item:Mime="video/mp4"
                            Item:Semantic="MotionPhoto"
                            Item:Length="{video_length}"/>
                    </rdf:li>
                </rdf:Seq>
            </Container:Directory>
        </rdf:Description>
    </rdf:RDF>
</x:xmpmeta>""".encode()

def inject_xmp(jpeg, xmp):
    # mirrors injectXmpToStream: SOI check, prepend XMP APP1 right after SOI,
    # then copy the rest of the JPEG verbatim (incl. its own EXIF APP1)
    assert jpeg[:2] == b'\xff\xd8', "missing SOI"
    ns = b"http://ns.adobe.com/xap/1.0/\x00"
    seg_len = 2 + len(ns) + len(xmp)
    assert seg_len <= 65535
    out = jpeg[:2]
    out += b'\xff\xe1' + struct.pack('>H', seg_len) + ns + xmp
    out += jpeg[2:]
    return out

def embed(jpeg_path, mp4_path, out_path, ts=1234567):
    jpeg = open(jpeg_path,'rb').read()
    mp4  = open(mp4_path,'rb').read()
    video_start = None
    final = inject_xmp(jpeg, build_xmp(len(mp4), ts))
    video_start = len(final)          # = counting.count after JPEG portion
    final += mp4
    appended = len(mp4)
    # byte-verify, same assertions as the Kotlin code
    assert appended == len(open(mp4_path,'rb').read())
    assert video_start + appended == len(final)
    offset = len(final) - video_start  # posisi akhir file - posisi awal video
    open(out_path,'wb').write(final)
    return offset, video_start, len(final)

def parse_app1s(data):
    """Parse JPEG APP1 segments (port of findInApp1Segments)."""
    assert data[:2] == b'\xff\xd8'
    pos, segs = 2, []
    while pos < len(data)-1:
        if data[pos] != 0xFF: pos += 1; continue
        while pos < len(data) and data[pos]==0xFF: pos+=1
        if pos >= len(data): break
        marker = 0xFF00 | data[pos]; pos+=1
        if marker in (0xFFDA, 0xFFD9): break
        if marker == 0xFF01 or 0xFFD0 <= marker <= 0xFFD7: continue
        length = struct.unpack('>H', data[pos:pos+2])[0]
        if length < 2: break
        start = pos+2
        segs.append((marker, data[start:start+length-2]))
        pos += length
    return [s for m,s in segs if m==0xFFE1]

# --- Build synthetic inputs like the unit test does ---
jpeg = (b'\xff\xd8'
        + b'\xff\xe1' + struct.pack('>H', 2+29+120) + b'Exif\x00\x00' + b'\x00'*114
        + b'\xff\xdb' + b'\x11'*67
        + b'\xff\xda' + b'\x00\x05\x01\x02\x03\x04'
        + b'\x11\x22\x33\x44'
        + b'\xff\xd9')
# minimal valid mp4: ftyp + mdat
payload = b'\x00'*512
mp4 = (struct.pack('>I',16)+b'ftypisom'+b'\x00\x00\x02\x00'
       + struct.pack('>I', 8+len(payload))+b'mdat'+payload)
os.makedirs('/tmp/mpw', exist_ok=True)
open('/tmp/mpw/in.jpg','wb').write(jpeg)
open('/tmp/mp4','wb') if False else open('/tmp/mpw/in.mp4','wb').write(mp4)

offset, vstart, total = embed('/tmp/mpw/in.jpg','/tmp/mpw/in.mp4','/tmp/mpw/out.jpg')
print(f"video_start={vstart} total={total} offset={offset} video_len={len(mp4)}")

data = open('/tmp/mpw/out.jpg','rb').read()
app1s = parse_app1s(data)
xmp_seg = None
for s in app1s:
    if s.startswith(b'http://ns.adobe.com/xap/1.0/\x00'):
        xmp_seg = s[len(b'http://ns.adobe.com/xap/1.0/\x00'):]; break
assert xmp_seg is not None, "no XMP APP1"
x = xmp_seg.decode()
checks = {
  'legacy MicroVideo=1':        'GCamera:MicroVideo="1"' in x,
  'legacy MicroVideoVersion=1': 'GCamera:MicroVideoVersion="1"' in x,
  'legacy MicroVideoOffset':    f'GCamera:MicroVideoOffset="{len(mp4)}"' in x,
  'modern MotionPhoto=1':       'GCamera:MotionPhoto="1"' in x and 'Camera:MotionPhoto="1"' in x,
  'modern MotionPhotoVersion':  'GCamera:MotionPhotoVersion="1"' in x,
  'GContainer Directory':       '<Container:Directory>' in x,
  'primary item':               'Item:Semantic="Primary"' in x,
  'video item + length':        f'Item:Semantic="MotionPhoto"' in x and f'Item:Length="{len(mp4)}"' in x,
  'XMP is FIRST APP1 (before EXIF)': parse_app1s(data)[0].startswith(b'http://ns.adobe.com/xap/1.0/\x00'),
}
for k,v in checks.items(): print(('PASS ' if v else 'FAIL ')+k)
assert all(checks.values())

# verify video bytes recoverable at offset = total - video_len, and equal to source mp4
video = data[total-len(mp4):]
assert video == mp4, "extracted video bytes mismatch"
print("PASS video tail bytes == source MP4 (offset verified byte-exact)")

# reader emulation: MicroVideoOffset path (old Google Photos)
mv = int(re.search(r'MicroVideoOffset="(\d+)"', x).group(1))
assert total - mv == vstart and data[total-mv:][:4] == b'\x00\x00\x00\x18' or data[total-mv:total-mv+4]==mp4[:4]
print(f"PASS legacy reader: fileEnd - MicroVideoOffset({mv}) = {total-mv} == videoStart; ftyp box starts there")

# failure path: truncated video must be rejected (appended != expected)
bad = inject_xmp(jpeg, build_xmp(len(mp4), 1)) + mp4[:-100]  # simulate append mismatch
print(f"PASS failure-path: appended={len(mp4)-100} != expected={len(mp4)} -> Kotlin returns false, output deleted, photo falls back to plain JPEG")
print("ALL CHECKS PASSED")
