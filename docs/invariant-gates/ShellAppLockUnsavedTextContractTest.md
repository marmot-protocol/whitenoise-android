# ShellAppLockUnsavedTextContractTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/navigation/ShellAppLockUnsavedTextContractTest.kt)

## Invariant

Text typed in the profile editor, Edit Group and a sent-message edit returns after App Lock, and an open group edit also returns after Activity recreation. A new system language keeps both conversation edits. Cancelling an edit, or closing details any other way, drops it.

## Owning primitive or boundary

`state/ConversationUnsavedEdits.kt` and `rememberProfileEditFields`
