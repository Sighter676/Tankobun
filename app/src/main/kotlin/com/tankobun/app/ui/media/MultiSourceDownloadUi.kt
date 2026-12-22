package com.tankobun.app.ui.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tankobun.app.LocalTankobunStyle
import com.tankobun.app.MainViewModel
import com.tankobun.app.R
import com.tankobun.app.state.TankobunUiState
import com.tankobun.app.tankobunString
import com.tankobun.app.logic.sourceMatchKey
import com.tankobun.app.ui.components.TankobunDialog
import com.tankobun.app.ui.components.TankobunDialogHeader
import com.tankobun.core.model.SourceSearchResult

@Composable
// Offers verified providers and lets users combine their uneven chapter catalogs.
internal fun MultiSourceDownloadDialog(
    state: TankobunUiState,
    viewModel: MainViewModel,
) {
    TankobunDialog(
        onDismiss = viewModel::closeMultiSourceDownloader,
        maxWidth = 560.dp,
        maxHeight = 760.dp,
    ) {
        TankobunDialogHeader(
            title = tankobunString(R.string.download_multi_source_title),
            onDismiss = viewModel::closeMultiSourceDownloader,
        )
        Text(
            tankobunString(R.string.download_multi_source_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.multiSourceDownloadLoading || state.multiSourceDownloadStarting) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(
                    tankobunString(
                        if (state.multiSourceDownloadLoading) {
                            R.string.download_multi_source_searching
                        } else {
                            R.string.download_multi_source_loading
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        if (!state.multiSourceDownloadLoading && state.multiSourceDownloadMatches.isEmpty()) {
            Text(
                tankobunString(
                    state.multiSourceDownloadMessage?.let { R.string.download_multi_source_no_matches }
                        ?: R.string.download_multi_source_no_matches,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        state.multiSourceDownloadMatches.forEach { match ->
            MultiSourceMatchRow(
                match = match,
                chapterCount = state.sourceMatchChapterCounts[match.sourceMatchKey()] ?: 0,
                selected = match.sourceMatchKey() in state.selectedMultiSourceMatchKeys,
                enabled = !state.multiSourceDownloadLoading && !state.multiSourceDownloadStarting,
                onToggle = { viewModel.toggleMultiSourceSource(match) },
            )
        }

        if (state.multiSourceDownloadMessage != null &&
            state.multiSourceDownloadMessage.isNotBlank() &&
            !state.multiSourceDownloadLoading
        ) {
            Text(
                state.multiSourceDownloadMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Text(
            tankobunString(
                R.string.download_multi_source_selected,
                state.selectedMultiSourceMatchKeys.size,
            ),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Button(
            onClick = viewModel::startMultiSourceDownload,
            enabled = state.selectedMultiSourceMatchKeys.size >= 2 &&
                !state.multiSourceDownloadLoading &&
                !state.multiSourceDownloadStarting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(tankobunString(R.string.download_multi_source_start))
        }
    }
}

@Composable
private fun MultiSourceMatchRow(
    match: SourceSearchResult,
    chapterCount: Int,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = LocalTankobunStyle.current.themeShapes.control,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggle() },
                enabled = enabled,
            )
            PlainSourceIcon(
                source = match.source,
                fallbackName = match.source.name,
                modifier = Modifier.size(38.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    match.source.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    match.manga.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Text(
                    tankobunString(R.string.download_multi_source_chapters, chapterCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
