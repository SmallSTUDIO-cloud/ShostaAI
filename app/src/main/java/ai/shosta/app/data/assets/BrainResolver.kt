package ai.shosta.app.data.assets

/**
 * Pure decision logic for "which brain should be active at startup", kept
 * free of Android dependencies so it is exhaustively unit-testable.
 *
 * Precedence (explicit user action always beats automatic discovery):
 *
 *  1. [BrainState.UserRegistrationValid] — the user picked a file via SAF
 *     (content://) and it is present and verified. Never overridden.
 *  2. [BrainState.UserRegistrationUnavailable] — a registration exists but
 *     the file can no longer be opened/verified. NEVER silently fall back to
 *     another copy; the UI shows a recovery chooser.
 *  3. [BrainState.NoRegistration] — no user choice on record: a validated
 *     shared "Shosta AI" copy wins over the app-private legacy copy; both
 *     auto-register without any setup clicks.
 */
enum class RegistrationState {
    /** Verified and accessible right now. */
    Valid,
    /** On record but cannot be opened/verified right now (deleted, permission lost, hash broken). */
    Unavailable,
    /** No registration on record (fresh install, cleared, or never set). */
    None,
}

sealed interface BrainDecision {
    /** Keep and load the user's content:// registration. */
    data object UseUserRegistration : BrainDecision
    /** Show the recovery chooser; never auto-switch away from the user's pick. */
    data object ShowRecovery : BrainDecision
    /** No user pick: verify + register the shared "Shosta AI" copy, then load. */
    data object AutoRegisterShared : BrainDecision
    /** No user pick and no shared copy: verify + register the app-private copy. */
    data object AutoRegisterAppManaged : BrainDecision
    /** Nothing valid anywhere: the normal "not installed" state. */
    data object NotInstalled : BrainDecision
}

object BrainResolver {

    /**
     * @param sharedValid   a structurally complete brain (size + SHA-256) was
     *                      found in the shared "Shosta AI" folder
     * @param appManagedValid an equivalent file exists in app-private storage
     */
    fun resolve(
        registration: RegistrationState,
        sharedValid: Boolean,
        appManagedValid: Boolean,
    ): BrainDecision = when (registration) {
        RegistrationState.Valid -> BrainDecision.UseUserRegistration
        RegistrationState.Unavailable -> BrainDecision.ShowRecovery
        RegistrationState.None -> when {
            sharedValid -> BrainDecision.AutoRegisterShared
            appManagedValid -> BrainDecision.AutoRegisterAppManaged
            else -> BrainDecision.NotInstalled
        }
    }
}
