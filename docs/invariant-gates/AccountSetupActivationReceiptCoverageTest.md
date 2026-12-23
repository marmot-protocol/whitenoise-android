# AccountSetupActivationReceiptCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/onboarding/setup/AccountSetupActivationReceiptCoverageTest.kt)

## Invariant

Account setup latches Open Chats as delivered only after the coordinator reports a real activation, so a normally declined activation stays retryable on the same controller.

## Owning primitive or boundary

`ui/onboarding/setup/AccountSetupController.kt` `openChats` and `AccountSetupCoordinator.finish`
