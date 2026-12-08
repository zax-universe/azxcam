package com.hinnka.mycamera.ui.settings

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.hinnka.mycamera.BuildConfig
import com.hinnka.mycamera.R
import com.hinnka.mycamera.about.AboutUpdateChecker
import com.hinnka.mycamera.ui.icons.AppIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val QRIS_RESOURCE_ID = com.hinnka.mycamera.R.drawable.qris_donate

/**
 * Elegant card dialog showing the QRIS donation image with a
 * "save image" action that stores it into the gallery via MediaStore.
 */
@Composable
fun DonationQrisCard(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var saving by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
        ) {
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = Color(0xFF1C1C1E)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(R.string.settings_donation),
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.settings_donation_description),
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color.White
                    ) {
                        Image(
                            painter = painterResource(QRIS_RESOURCE_ID),
                            contentDescription = stringResource(R.string.donation_qris_description),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        enabled = !saving,
                        onClick = {
                            saving = true
                            val saved = saveQrisImageToGallery(context)
                            saving = false
                            Toast.makeText(
                                context,
                                if (saved) R.string.donation_image_saved else R.string.donation_image_save_failed,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    ) {
                        Text(text = stringResource(R.string.donation_save_image))
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(onClick = onDismiss) {
                        Text(text = stringResource(R.string.close))
                    }
                }
            }
        }
    }
}

private fun saveQrisImageToGallery(context: Context): Boolean {
    return try {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "AzxCam_QRIS_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AzxCam")
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        resolver.openOutputStream(uri)?.use { output ->
            BitmapFactory.decodeResource(context.resources, QRIS_RESOURCE_ID)
                .compress(Bitmap.CompressFormat.JPEG, 95, output)
        } ?: return false
        true
    } catch (error: Exception) {
        false
    }
}

private enum class AboutUpdateState {
    IDLE,
    CHECKING,
    LATEST,
    AVAILABLE
}

/**
 * Professional About section: developer identity, repository link,
 * GitHub Releases update detection, Telegram links, websites and
 * GPL attribution. Rendered as rows inside the Help & About section.
 */
@Composable
fun ColumnScope.AboutInfoSection() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var updateState by remember { mutableStateOf(AboutUpdateState.IDLE) }
    var updateTag by remember { mutableStateOf("") }
    var updateUrl by remember { mutableStateOf("") }

    SettingCategoryDividerCompat()

    LinkSettingRow(
        title = stringResource(R.string.about_developer),
        description = AboutUpdateChecker.DEVELOPER_EMAIL,
        onClick = { openExternalUrlCompat(context, "mailto:${AboutUpdateChecker.DEVELOPER_EMAIL}") }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.about_repository),
        description = "github.com/zax-universe/azxcam",
        onClick = { openExternalUrlCompat(context, AboutUpdateChecker.REPOSITORY_URL) }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.settings_check_update),
        description = when (updateState) {
            AboutUpdateState.CHECKING -> stringResource(R.string.update_checking)
            AboutUpdateState.LATEST -> stringResource(R.string.update_no_update)
            AboutUpdateState.AVAILABLE -> stringResource(R.string.about_update_available, updateTag)
            AboutUpdateState.IDLE -> stringResource(R.string.about_update_check_tap)
        },
        onClick = {
            if (updateState == AboutUpdateState.AVAILABLE) {
                openExternalUrlCompat(context, updateUrl)
            } else if (updateState != AboutUpdateState.CHECKING) {
                updateState = AboutUpdateState.CHECKING
                coroutineScope.launch(Dispatchers.IO) {
                    val release = runCatching { AboutUpdateChecker.fetchLatestRelease() }.getOrNull()
                    val newer = release != null &&
                        AboutUpdateChecker.isNewer(BuildConfig.VERSION_NAME, release.tagName)
                    withContext(Dispatchers.Main) {
                        if (newer && release != null) {
                            updateTag = release.tagName
                            updateUrl = release.htmlUrl
                            updateState = AboutUpdateState.AVAILABLE
                        } else {
                            updateState = AboutUpdateState.LATEST
                        }
                    }
                }
            }
        }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.about_telegram_channel),
        description = "t.me/ambadev",
        onClick = { openExternalUrlCompat(context, AboutUpdateChecker.TELEGRAM_CHANNEL_URL) }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.settings_community_group),
        description = "t.me/azxcam",
        onClick = { openExternalUrlCompat(context, AboutUpdateChecker.TELEGRAM_COMMUNITY_URL) }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.about_website),
        description = "azx.web.id",
        onClick = { openExternalUrlCompat(context, AboutUpdateChecker.WEBSITE_URL) }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.about_website_cam),
        description = "cam.azx.web.id",
        onClick = { openExternalUrlCompat(context, AboutUpdateChecker.CAMERA_WEBSITE_URL) }
    )

    HorizontalDivider(
        color = Color.White.copy(alpha = 0.1f),
        modifier = Modifier.padding(vertical = 8.dp)
    )

    LinkSettingRow(
        title = stringResource(R.string.about_gpl_attribution_title),
        description = stringResource(R.string.about_gpl_attribution),
        onClick = { openExternalUrlCompat(context, AboutUpdateChecker.GPL_SOURCE_URL) }
    )
}

@Composable
private fun LinkSettingRow(
    title: String,
    description: String,
    onClick: () -> Unit
) {
    androidx.compose.foundation.layout.Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = Color.White,
                fontSize = 16.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = description,
                color = Color.White.copy(alpha = 0.6f),
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Icon(
            imageVector = AppIcons.ChevronRight,
            contentDescription = null,
            tint = Color.White.copy(alpha = 0.6f)
        )
    }
}

@Composable
private fun SettingCategoryDividerCompat() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
            .height(1.dp)
            .background(Color.White.copy(alpha = 0.1f))
    )
}

private fun openExternalUrlCompat(context: Context, url: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
