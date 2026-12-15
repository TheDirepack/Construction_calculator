package com.thedirepack.constructioncalc.feature.drawings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * The one dialog frame used across the drawing editor.
 *
 * An `AlertDialog` sizes its body to the content, so on a 360dp-tall landscape screen (or once the
 * keyboard opens) the buttons were pushed off the bottom and long lists were clipped. This scaffold
 * instead gives the body the leftover height between a fixed header and a fixed footer
 * (`Modifier.weight(1f)`), so:
 *
 *  - [scrollBody] bodies scroll inside that space and never clip;
 *  - lazy bodies (`LazyColumn` / `LazyVerticalGrid` given `Modifier.weight(1f)`) get a bounded
 *    height instead of an unbounded one;
 *  - the footer buttons are always visible, above the keyboard, because of `imePadding()`.
 *
 * It behaves like a dialog otherwise: scrim, tap-outside to dismiss, a capped width.
 */
@Composable
internal fun EditorDialogScaffold(
    onDismiss: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    confirmButton: @Composable (() -> Unit)? = null,
    scrollBody: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        // Full-window box so the dialog stays centred, capped in width, and above the keyboard.
        Box(
            Modifier.fillMaxSize().imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = modifier
                    .widthIn(max = 560.dp)
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                shape = MaterialTheme.shapes.extraLarge,
                tonalElevation = AlertDialogDefaults.TonalElevation,
            ) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 8.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // The body takes the leftover height; the footer keeps its place at the bottom.
                    Box(Modifier.weight(1f, fill = false)) {
                        if (scrollBody) {
                            Column(
                                Modifier.verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                content = content,
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
                        }
                    }
                    if (dismissButton != null || confirmButton != null) {
                        Spacer(Modifier.height(4.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            dismissButton?.invoke()
                            confirmButton?.invoke()
                        }
                    }
                }
            }
        }
    }
}