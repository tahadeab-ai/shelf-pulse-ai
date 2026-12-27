#pragma once

#include <memory>
#include <utility>

namespace shelfpulse {

/**
 * Full model initialization owns a fresh detector/tracker pair. The caller
 * holds the process engine lock throughout this operation. Retire the old
 * pair first (no simultaneous models), keep partially loaded candidates
 * private, and publish only after both are ready.
 *
 * Returned failure leaves both slots empty. In exception-enabled builds,
 * ordinary factory/loader unwinding also destroys private candidates.
 * No-exceptions builds cannot recover from fatal native allocation/abort.
 * This is fail-closed publication, not restoration of a prior active model.
 */
template <typename Detector, typename Tracker, typename MakeDetector,
          typename LoadDetector, typename MakeTracker>
bool replace_runtime_fail_closed(
    std::unique_ptr<Detector>& detector,
    std::unique_ptr<Tracker>& tracker,
    MakeDetector&& make_detector,
    LoadDetector&& load_detector,
    MakeTracker&& make_tracker) {
    tracker.reset();
    detector.reset();

    auto candidate = std::forward<MakeDetector>(make_detector)();
    if (!candidate || !std::forward<LoadDetector>(load_detector)(*candidate)) return false;

    auto candidate_tracker = std::forward<MakeTracker>(make_tracker)();
    if (!candidate_tracker) return false;

    detector = std::move(candidate);
    tracker = std::move(candidate_tracker);
    return true;
}

/**
 * Backend changes reload the already published detector in place under the
 * process engine lock. Keep the exact pair on success (Kotlin preserves its
 * epochs), but retire both when a reload fails or the pair is incomplete.
 * Returned failure and ordinary unwind release partially reloaded state;
 * fatal native aborts in no-exceptions builds are not recoverable here.
 */
template <typename Detector, typename Tracker, typename ReloadDetector>
bool reload_runtime_fail_closed(
    std::unique_ptr<Detector>& detector,
    std::unique_ptr<Tracker>& tracker,
    ReloadDetector&& reload_detector) {
    struct RetireOnFailure {
        std::unique_ptr<Detector>& detector;
        std::unique_ptr<Tracker>& tracker;
        bool keep;
        ~RetireOnFailure() {
            if (!keep) {
                tracker.reset();
                detector.reset();
            }
        }
    } retirement{detector, tracker, false};

    if (!detector || !tracker) return false;
    retirement.keep = std::forward<ReloadDetector>(reload_detector)(*detector);
    return retirement.keep;
}

} // namespace shelfpulse
