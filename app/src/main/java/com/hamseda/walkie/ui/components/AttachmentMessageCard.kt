package com.hamseda.walkie.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Compact file bubble for one-to-one offline attachments. */
@Composable
fun AttachmentMessageCard(
    name: String,
    mimeType: String,
    sizeBytes: Long,
    time: String,
    isFromMe: Boolean,
    dark: Boolean,
    onClick: () -> Unit,
) {
    val background = when {
        dark && isFromMe -> Color(0xFF29434A)
        dark -> Color(0xFF30383D)
        isFromMe -> Color(0xFFE0F4E7)
        else -> Color.White
    }
    val foreground = if (dark) Color(0xFFF0F3F4) else Color(0xFF243238)
    val secondary = if (dark) Color(0xFFB7C4C8) else Color(0xFF607176)
    Surface(
        onClick = onClick,
        modifier = Modifier.width(260.dp),
        shape = RoundedCornerShape(16.dp),
        color = background,
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (dark) Color(0xFF43565C) else Color(0xFFE9EFF0),
                modifier = Modifier.size(42.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.AttachFile,
                    contentDescription = null,
                    tint = if (dark) Color.White else Color(0xFF40565D),
                    modifier = Modifier.padding(10.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    color = foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = formatAttachmentSize(sizeBytes) + " · " +
                        mimeType.substringAfter('/').uppercase(Locale.ROOT),
                    color = secondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.size(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(time, color = secondary, fontSize = 10.sp)
                }
            }
        }
    }
}

private fun formatAttachmentSize(sizeBytes: Long): String = when {
    sizeBytes < 1024L -> "$sizeBytes B"
    sizeBytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KB", sizeBytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.2f MB", sizeBytes / (1024.0 * 1024.0))
}
