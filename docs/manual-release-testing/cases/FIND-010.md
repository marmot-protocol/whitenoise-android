<!-- legacy-sha256: 5e3b9c14375cd048fc9fd9748513efe5941705ee572cb5ed98f2b1c1f7c5e37b -->

1. [ ] **FIND-010 — Voice search** — Type a query in Chats and tap the microphone. Grant access if prompted and speak a different synthetic query. Repeat by canceling the recognizer, then by rotating the device while it is open and completing recognition. Also tap the microphone on a device with no recognizer.
    → **Expected:** The trimmed first transcript replaces the typed query once and updates results as typing would. Cancellation preserves the query. A result returned after rotation still reaches search once. The existing voice-unavailable message appears when no recognizer is installed, and typing still works.
