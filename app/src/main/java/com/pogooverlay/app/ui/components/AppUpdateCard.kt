package com.pogooverlay.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pogooverlay.app.core.update.AppUpdateState
import com.pogooverlay.app.core.update.RemoteReleaseInfo
import com.pogooverlay.app.ui.theme.PokedexBorder
import com.pogooverlay.app.ui.theme.PokedexDanger
import com.pogooverlay.app.ui.theme.PokedexInk
import com.pogooverlay.app.ui.theme.PokedexMuted
import com.pogooverlay.app.ui.theme.PokedexSubtle
import com.pogooverlay.app.ui.theme.PokedexSuccess
import com.pogooverlay.app.ui.theme.PokedexSurface
import java.util.Locale

@Composable
fun AppUpdateCard(
    currentVersion: String,
    currentBuild: Long,
    updateState: AppUpdateState,
    onCheckForUpdate: () -> Unit,
    onStartUpdate: (RemoteReleaseInfo) -> Unit,
    onCancelDownload: () -> Unit,
    onRetryCachedInstall: () -> Unit,
    onConfirmPendingInstall: () -> Unit,
    onOpenFallbackInstaller: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val badgeInfo = when (updateState) {
        is AppUpdateState.Idle -> "v$currentVersion" to PokedexMuted
        is AppUpdateState.Checking -> "Checking" to PokedexInk
        is AppUpdateState.UpToDate -> {
            val label = if (updateState.noPublishedRelease) "No Release" else "Up to Date"
            label to PokedexSuccess
        }
        is AppUpdateState.Available -> "v${updateState.release.version}" to PokedexSuccess
        is AppUpdateState.Downloading -> "Downloading" to PokedexInk
        is AppUpdateState.Verifying -> "Verifying" to PokedexInk
        is AppUpdateState.PermissionRequired -> "Permission" to PokedexDanger
        is AppUpdateState.Installing -> "Installing" to PokedexInk
        is AppUpdateState.UserConfirmationRequired -> "Confirm" to PokedexSuccess
        is AppUpdateState.Error -> {
            val label = if (updateState.uninstallRequired) "Reinstall" else "Error"
            label to PokedexDanger
        }
    }

    val iconTint = when (updateState) {
        is AppUpdateState.UpToDate,
        is AppUpdateState.Available,
        is AppUpdateState.UserConfirmationRequired,
        -> PokedexSuccess

        is AppUpdateState.PermissionRequired,
        is AppUpdateState.Error,
        -> PokedexDanger

        else -> PokedexInk
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = PokedexSurface,
        border = BorderStroke(1.dp, PokedexBorder),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (updateState) {
                    is AppUpdateState.Checking,
                    is AppUpdateState.Verifying,
                    is AppUpdateState.Installing,
                    -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = PokedexInk,
                    )

                    is AppUpdateState.UpToDate -> Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(22.dp),
                    )

                    is AppUpdateState.PermissionRequired,
                    is AppUpdateState.Error,
                    -> Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(22.dp),
                    )

                    else -> Icon(
                        imageVector = Icons.Rounded.SystemUpdateAlt,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "App Updates",
                            color = PokedexInk,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (badgeInfo.second == PokedexMuted) {
                                PokedexSubtle
                            } else {
                                badgeInfo.second.copy(alpha = 0.12f)
                            },
                        ) {
                            Text(
                                text = badgeInfo.first,
                                color = badgeInfo.second,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    }

                    Text(
                        text = when (updateState) {
                            is AppUpdateState.Idle ->
                                "Installed: v$currentVersion (build $currentBuild). Checks GitHub releases in-app."

                            is AppUpdateState.Checking ->
                                "Checking for a newer PokeDeck release..."

                            is AppUpdateState.UpToDate ->
                                if (updateState.noPublishedRelease) {
                                    "Installed: v${updateState.currentVersion} (build ${updateState.currentBuild}). No published release found yet."
                                } else {
                                    "You are on the latest version (v${updateState.currentVersion}, build ${updateState.currentBuild})."
                                }

                            is AppUpdateState.Available ->
                                "PokeDeck v${updateState.release.version} is ready to download."

                            is AppUpdateState.Downloading -> {
                                val downloaded = formatBytes(updateState.bytesDownloaded)
                                val total = if (updateState.totalBytes > 0L) {
                                    " / ${formatBytes(updateState.totalBytes)}"
                                } else {
                                    ""
                                }
                                "Downloading v${updateState.release.version}: $downloaded$total"
                            }

                            is AppUpdateState.Verifying ->
                                "Verifying APK integrity and signature..."

                            is AppUpdateState.PermissionRequired ->
                                "Allow \"Install unknown apps\" for PokeDeck in Settings. The install resumes automatically when you return."

                            is AppUpdateState.Installing ->
                                "Preparing Android installer for v${updateState.release.version}..."

                            is AppUpdateState.UserConfirmationRequired ->
                                "Tap Confirm Install to finish updating to v${updateState.release.version}."

                            is AppUpdateState.Error -> updateState.message
                        },
                        color = PokedexMuted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }

                when (updateState) {
                    is AppUpdateState.Idle,
                    is AppUpdateState.UpToDate,
                    -> OutlinedButton(
                        onClick = onCheckForUpdate,
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, PokedexInk),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = "Check",
                            color = PokedexInk,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    is AppUpdateState.Downloading -> TextButton(
                        onClick = onCancelDownload,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "Cancel",
                            color = PokedexDanger,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }

                    else -> Unit
                }
            }

            when (updateState) {
                is AppUpdateState.Available -> {
                    if (updateState.release.releaseNotes.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = PokedexSubtle,
                            border = BorderStroke(1.dp, PokedexBorder),
                        ) {
                            Text(
                                text = updateState.release.releaseNotes,
                                color = PokedexInk,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { onStartUpdate(updateState.release) },
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PokedexInk,
                                contentColor = Color.White,
                            ),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "Download & Install",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        if (updateState.release.apkSizeBytes != null && updateState.release.apkSizeBytes > 0L) {
                            Text(
                                text = formatBytes(updateState.release.apkSizeBytes),
                                color = PokedexMuted,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }

                is AppUpdateState.Downloading -> {
                    if (updateState.totalBytes > 0L) {
                        val progress = (updateState.bytesDownloaded.toFloat() / updateState.totalBytes.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = PokedexInk,
                            trackColor = PokedexSubtle,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = PokedexInk,
                            trackColor = PokedexSubtle,
                        )
                    }
                }

                is AppUpdateState.PermissionRequired -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onRetryCachedInstall,
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PokedexInk,
                                contentColor = Color.White,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "Open Settings / Retry",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        OutlinedButton(
                            onClick = onCheckForUpdate,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, PokedexBorder),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "Check Again",
                                color = PokedexInk,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                is AppUpdateState.UserConfirmationRequired -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onConfirmPendingInstall,
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PokedexInk,
                                contentColor = Color.White,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "Confirm Install",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenFallbackInstaller,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, PokedexBorder),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "Open System Installer",
                                color = PokedexInk,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                is AppUpdateState.Error -> {
                    if (updateState.uninstallRequired) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = PokedexDanger.copy(alpha = 0.08f),
                            border = BorderStroke(1.dp, PokedexDanger.copy(alpha = 0.25f)),
                        ) {
                            Text(
                                text = "Uninstall this copy once, then install the latest signed release APK. Future updates will install in-place without losing your data.",
                                color = PokedexInk,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (updateState.retryable) {
                            OutlinedButton(
                                onClick = if (updateState.apkPath != null) onRetryCachedInstall else onCheckForUpdate,
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, PokedexInk),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = if (updateState.apkPath != null) "Retry Install" else "Retry Check",
                                    color = PokedexInk,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = onCheckForUpdate,
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, PokedexBorder),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = "Check Again",
                                    color = PokedexInk,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }

                else -> Unit
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return String.format(Locale.ROOT, "%.1f MB", mb)
}
