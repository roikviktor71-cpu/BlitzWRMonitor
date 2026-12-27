# OCR redesign — BlitzWRMonitor

## Goal
Replace fixed-coordinate/fixed-seven-row OCR with a layout-aware roster pipeline while preserving MediaProjection, the compact overlay, and exact Wargaming EU account verification.

## Non-negotiable constraints
- Do not depend on root access or private WoT Blitz app storage.
- Do not treat a successful Gradle build as proof of in-game OCR accuracy.
- Never send unverified OCR guesses to the overlay as confirmed accounts.
- Keep the existing overlay and Wargaming API unless a measured defect requires a change.

## Pipeline
1. Capture: MediaProjection frame with actual frame dimensions and explicit orientation metadata.
2. Screen-state detection: classify loading roster / countdown roster / ordinary battle HUD.
3. Candidate regions: detect text-line geometry and team-column alignment from OCR boxes and image structure; no hard-coded seven equal-height slices.
4. OCR engines: run ML Kit and PaddleOCR against the exact same captured frames in a benchmark harness. Compare nickname-level precision, recall, latency, and false positives. Do not select an engine based on a vendor/author accuracy claim.
5. Row association: cluster detected text by vertical centers and column alignment; preserve separate nickname and vehicle-name fields.
6. Temporal tracking: combine multiple frames using confidence, geometric consistency, and stable candidate identity rather than a raw repeated-vote threshold.
7. Verification: exact Wargaming EU nickname lookup, then account statistics. Display verified partial results and explain unresolved rows.
8. Overlay: retain the floating control; update the panel incrementally without flicker.

## Benchmark protocol
- Use identical, unmodified screenshots captured from the target Samsung device for both engines.
- Label each visible player nickname and its bounding box; separately label vehicle labels and non-player UI text.
- Include both roster layouts, different resolutions/scales, clan tags, similar-looking glyphs, and partial/occluded rows.
- Report per-frame and aggregate precision/recall, exact nickname match rate, false-positive rate, and processing time.
- Do not claim a winner until the same test set has been processed by both engines.

## Implementation stages
- Stage A: isolate capture geometry and screen-state detection; add diagnostic export of frame size/orientation and candidate boxes.
- Stage B: add adaptive row/column detection and nickname-vs-vehicle classification.
- Stage C: add ML Kit/PaddleOCR benchmark adapter and run both on the same screenshot corpus.
- Stage D: integrate the better measured engine (or an ensemble if justified), then tune temporal tracking.
- Stage E: regression tests, clean Android build, APK integrity check, and on-device validation.

## Current known issues in the previous implementation
- Crop regions are fixed normalized rectangles.
- Some fallback paths divide a crop into seven equal rows.
- The capture path assumes a portrait buffer should be rotated 90 degrees; this needs explicit geometry validation.
- Full-frame OCR currently filters candidates using fixed x/y bands, so it is not truly layout-adaptive.

## Inputs needed for real accuracy validation
A small set of raw screenshots from the actual game on the target device, ideally covering loading and countdown roster screens. Keep them unedited so OCR geometry and scaling are measurable. Screenshots should avoid showing personal notifications or unrelated private information.
