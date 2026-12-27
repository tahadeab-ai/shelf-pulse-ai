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
 * Failure, including a throwing factory/loader, leaves both slots empty.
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

} // namespace shelfpulse
