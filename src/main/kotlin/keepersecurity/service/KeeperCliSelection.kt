package keepersecurity.service

import com.intellij.ide.util.PropertiesComponent
import keepersecurity.model.KeeperCliFlavor
import keepersecurity.model.KeeperCliInstall

/**
 * No usable Keeper CLI: the saved choice is gone, or nothing is installed. The
 * message is written for the user and is shown as is. Retrying can't fix it, so
 * [keepersecurity.util.KeeperCommandUtils.executeCommandWithRetry] rethrows it
 * without retrying.
 */
class KeeperCliUnavailableException(message: String) : IllegalStateException(message)

/**
 * Decides which detected CLI the plugin uses, and remembers the user's explicit choice.
 *
 * Rules ([resolve]):
 *  1. A saved choice that is still installed wins.
 *  2. A saved choice that is no longer installed is an error. There's no silent
 *     fallback to another CLI, because Commander and each SMK host talk to
 *     different servers and vaults.
 *  3. With no saved choice, a single install is used as-is.
 *  4. With no saved choice and several installs, a regular (non-module) Keeper
 *     Commander is preferred, which matches the behavior before SMK support. Then
 *     SMK (first host alphabetically), then the first install. The result is
 *     flagged so the caller can tell the user how to switch.
 *
 * The caller persists the first resolution (from rule 3 or 4), so from then on
 * the vault only changes through an explicit "Switch Keeper CLI", even if
 * another CLI is installed later.
 */
object KeeperCliSelection {
    private const val PREF_SELECTED_ID = "keeper.cli.selected.id"
    private const val PREF_SELECTED_LABEL = "keeper.cli.selected.label"

    data class Saved(val id: String, val label: String?)

    sealed interface Resolution {
        data class Active(val install: KeeperCliInstall, val autoPickedFromMany: Boolean) : Resolution
        data class SavedMissing(val saved: Saved, val available: List<KeeperCliInstall>) : Resolution
        data object NoneFound : Resolution
    }

    fun resolve(installs: List<KeeperCliInstall>, saved: Saved?): Resolution {
        if (saved != null) {
            val match = installs.firstOrNull { it.id == saved.id }
            return if (match != null) Resolution.Active(match, autoPickedFromMany = false)
            else Resolution.SavedMissing(saved, installs)
        }
        return when (installs.size) {
            0 -> Resolution.NoneFound
            1 -> Resolution.Active(installs.single(), autoPickedFromMany = false)
            else -> {
                val preferred = installs.firstOrNull { it.flavor == KeeperCliFlavor.COMMANDER && !it.isModule }
                    ?: installs.filter { it.flavor == KeeperCliFlavor.SMK }.minByOrNull { it.smkHost ?: it.path }
                    ?: installs.first()
                Resolution.Active(preferred, autoPickedFromMany = true)
            }
        }
    }

    fun loadSaved(): Saved? {
        val props = PropertiesComponent.getInstance()
        val id = props.getValue(PREF_SELECTED_ID)?.takeIf { it.isNotBlank() } ?: return null
        return Saved(id, props.getValue(PREF_SELECTED_LABEL))
    }

    fun save(install: KeeperCliInstall) {
        val props = PropertiesComponent.getInstance()
        props.setValue(PREF_SELECTED_ID, install.id)
        props.setValue(PREF_SELECTED_LABEL, install.displayLabel())
    }
}
