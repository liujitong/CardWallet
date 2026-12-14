package xyz.mlxkj.cradwallet.ui.component

import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider

/**
 * 弹窗表单内容的高度上限。
 *
 * **键盘一弹出，输入法会盖住屏幕下半截**（1080×2400 实测键盘上沿在 y≈1520，
 * 也就是 650dp 左右的高度）：弹窗比这个还高，底部的「保存 / 修改」就看不见也点不着。
 * 五百六十 dp 的那个版本就是这样，输入框一聚焦，确认按钮整个掉进键盘里。
 *
 * 表单内容自己滚动，**别让弹窗整体超过这个高度**。
 */
val DialogFormMaxHeight = 400.dp

/**
 * 让**弹窗**在输入法弹出时整体上移。
 *
 * Compose 的 AlertDialog 是独立窗口，得显式告诉它跟着键盘收缩（Activity 上配的
 * `adjustResize` 传不到这里）：键盘弹出后窗口可用区变小，弹窗重新居中到更高的位置。
 * 光有它还不够——内容本身要足够矮（用 [DialogFormMaxHeight]），否则窗内容还是会
 * 溢出到键盘底下。
 *
 * 用法：在 AlertDialog 的 `text = {}` 里**第一行**调用。
 */
@Composable
fun DialogAvoidKeyboard() {
    val view = LocalView.current
    DisposableEffect(view) {
        // view.parent 常常不是 provider 那一层，往上走一段找到弹窗窗口。
        var cursor: Any? = view.parent
        while (cursor != null && cursor !is DialogWindowProvider) cursor = (cursor as? View)?.parent
        (cursor as? DialogWindowProvider)?.window
            ?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // 弹窗关掉时窗口一起销毁，不必还原。
        onDispose {}
    }
}
