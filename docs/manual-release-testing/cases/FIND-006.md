<!-- legacy-sha256: 1409559e8d22ec1cf6da643ec2e7442ec3dec4073bc9ab9c07c78fc1a8899fa3 -->

1. [ ] **FIND-006 — Invalid `npub` search** — Paste a checksum-invalid `npub` or an ambiguous multi-item clip with access allowed; repeat through the system fallback with GrapheneOS Paste only.
    Then paste a synthetic clip of the letter `z` repeated 16,000 times, just under the 16 KiB paste limit.
    → **Expected:** A specific invalid-identifier result appears, raw ambiguous clipboard text is not inserted, and no conversation starts.
    A readable but rejected clip does not open an unnecessary second Paste menu.
    Cancelling the fallback or disabling/leaving the field does not insert text.
    The long clip holds no identity, so it is handled as a normal paste without a pause, and the screen stays responsive.
