package com.rommel.translator.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rommel.translator.AppEvents
import com.rommel.translator.archive.ExtractedApk
import com.rommel.translator.archive.StorageCheck
import com.rommel.translator.archive.TrackedFile

@Composable
internal fun rememberApkDetails(uri: Uri, entry: FileEntry): ApkDetails? =
    rememberApkDetails(TrackedFile(uri.toString(), entry.name, entry.size, entry.modified))

@Composable
private fun rememberApkDetails(file: TrackedFile): ApkDetails? {
    val context = LocalContext.current.applicationContext
    var info by remember(file) { mutableStateOf(ApkDetailsCache.cached(file)) }
    LaunchedEffect(file) {
        if (info == null) info = ApkDetailsCache.load(context, file)
    }
    return info
}

@Composable
internal fun ApkVersionComparison(info: ApkDetails) {
    val context = LocalContext.current.applicationContext
    val resume by AppEvents.resumeTick.collectAsState()
    var comparison by remember(info.packageName, info.versionCode) { mutableStateOf<String?>(null) }
    LaunchedEffect(info.packageName, info.versionCode, resume) {
        comparison = installedComparison(context, info)
    }
    comparison?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ApkIcon(info: ApkDetails?, size: Dp) {
    val shape = RoundedCornerShape(12.dp)
    val icon = info?.icon
    if (icon != null) {
        Image(icon.asImageBitmap(), null, Modifier.size(size).clip(shape))
    } else {
        Box(Modifier.sizeIn(minWidth = size, minHeight = size)
            .background(MaterialTheme.colorScheme.primaryContainer, shape).padding(4.dp),
            contentAlignment = Alignment.Center) {
            Text("APK", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

@Composable
internal fun ApkSummary(apk: ExtractedApk, compact: Boolean = false) {
    val info = rememberApkDetails(TrackedFile(apk.uri, apk.name, apk.size, apk.modified))
    val label = info?.label?.takeIf { it.isNotBlank() } ?: apk.name
    val secondary = buildList {
        info?.version?.takeIf { it.isNotBlank() }?.let { add(it) }
        add(StorageCheck.size(apk.size))
        if (label != apk.name) add(apk.name)
        if (compact || label == apk.name) add(apk.folder)
    }.joinToString(" · ")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ApkIcon(info, if (compact) 40.dp else 48.dp)
        Column(Modifier.weight(1f)) {
            Text(label, style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(secondary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (compact) 3 else 2, overflow = TextOverflow.Ellipsis)
            if (info != null) ApkVersionComparison(info)
        }
    }
}
