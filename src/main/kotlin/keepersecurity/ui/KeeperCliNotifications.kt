package keepersecurity.ui

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import keepersecurity.action.KeeperSwitchCliAction
import keepersecurity.service.KeeperShellService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Balloon shown when several Keeper CLIs are installed and the plugin picked one
 * automatically. Its link opens the *Switch Keeper CLI* picker.
 *
 * [KeeperShellService] only exposes a callback ([KeeperShellService.autoPickListener]),
 * so the service itself stays free of UI code. [install] wires the two together once
 * per IDE session. The listener captures no Project: the link takes the project from
 * the click, so a closed project is never kept alive or used.
 */
object KeeperCliNotifications {
    /** Must match the `<notificationGroup>` id registered in plugin.xml. */
    private const val NOTIFICATION_GROUP_ID = "Keeper Security"

    private val installed = AtomicBoolean(false)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        KeeperShellService.autoPickListener = { picked, all ->
            NotificationGroupManager.getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP_ID)
                .createNotification(
                    "Keeper CLI selected automatically",
                    "Found ${all.size} Keeper CLIs. Using ${picked.displayLabel()}.<br/>" +
                        "Use <b>Tools | Keeper Vault | Switch Keeper CLI</b> to choose another.",
                    NotificationType.INFORMATION
                )
                .addAction(NotificationAction.createExpiring("Switch Keeper CLI...") { e, _ ->
                    val project = e.project?.takeUnless { it.isDisposed } ?: return@createExpiring
                    KeeperSwitchCliAction.showPicker(project)
                })
                .notify(null)
        }
    }
}
