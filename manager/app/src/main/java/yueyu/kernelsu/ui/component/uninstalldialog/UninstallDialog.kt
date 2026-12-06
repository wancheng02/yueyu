package yueyu.kernelsu.ui.component.uninstalldialog

import androidx.compose.runtime.Composable
import yueyu.kernelsu.ui.LocalUiMode
import yueyu.kernelsu.ui.UiMode

@Composable
fun UninstallDialog(
    show: Boolean,
    onDismissRequest: () -> Unit
) {
    when (LocalUiMode.current) {
        UiMode.Miuix -> UninstallDialogMiuix(show, onDismissRequest)
        UiMode.Material -> UninstallDialogMaterial(show, onDismissRequest)
    }
}
