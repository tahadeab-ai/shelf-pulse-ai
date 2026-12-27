#include "runtime_candidate_owner.h"

#include <cassert>
#include <iostream>
#include <initializer_list>
#include <memory>
#include <stdexcept>

#if defined(SHELFPULSE_EXPECT_EXCEPTIONS) && !defined(__cpp_exceptions) && !defined(__EXCEPTIONS)
#error "Exception-enabled candidate fixture requires compiler exception support"
#endif
#if defined(SHELFPULSE_EXPECT_NO_EXCEPTIONS) && (defined(__cpp_exceptions) || defined(__EXCEPTIONS))
#error "No-exceptions candidate fixture unexpectedly has compiler exception support"
#endif

namespace {

struct Lifetime {
    int detectors = 0;
    int trackers = 0;
    int detector_destructions = 0;
    int tracker_destructions = 0;
};

struct FakeDetector {
    explicit FakeDetector(Lifetime& lifetime) : lifetime(lifetime) { ++lifetime.detectors; }
    ~FakeDetector() { --lifetime.detectors; ++lifetime.detector_destructions; }
    Lifetime& lifetime;
    bool loaded = false;
};

struct FakeTracker {
    explicit FakeTracker(Lifetime& lifetime) : lifetime(lifetime) { ++lifetime.trackers; }
    ~FakeTracker() { --lifetime.trackers; ++lifetime.tracker_destructions; }
    Lifetime& lifetime;
};

void success_retires_old_pair_and_publishes_complete_candidate() {
    Lifetime life;
    auto detector = std::make_unique<FakeDetector>(life);
    auto tracker = std::make_unique<FakeTracker>(life);
    int loads = 0;
    int tracker_creations = 0;
    const bool success = shelfpulse::replace_runtime_fail_closed(
        detector, tracker,
        [&] {
            assert(!detector && !tracker);
            assert(life.detectors == 0 && life.trackers == 0);
            return std::make_unique<FakeDetector>(life);
        },
        [&](FakeDetector& candidate) {
            ++loads;
            assert(!detector && !tracker);
            assert(life.detectors == 1 && life.trackers == 0);
            candidate.loaded = true;
            return true;
        },
        [&] {
            ++tracker_creations;
            assert(!detector && !tracker);
            assert(loads == 1);
            return std::make_unique<FakeTracker>(life);
        });
    assert(success && detector && detector->loaded && tracker);
    assert(loads == 1 && tracker_creations == 1);
    assert(life.detectors == 1 && life.trackers == 1);
    assert(life.detector_destructions == 1 && life.tracker_destructions == 1);
    tracker.reset();
    detector.reset();
    assert(life.detectors == 0 && life.trackers == 0);
    assert(life.detector_destructions == 2 && life.tracker_destructions == 2);
}

void failed_load_reclaims_partial_candidate_without_creating_tracker() {
    Lifetime life;
    auto detector = std::make_unique<FakeDetector>(life);
    auto tracker = std::make_unique<FakeTracker>(life);
    int tracker_creations = 0;
    const bool success = shelfpulse::replace_runtime_fail_closed(
        detector, tracker,
        [&] { return std::make_unique<FakeDetector>(life); },
        [&](FakeDetector&) {
            assert(!detector && !tracker);
            assert(life.detectors == 1 && life.trackers == 0);
            return false;
        },
        [&] {
            ++tracker_creations;
            return std::make_unique<FakeTracker>(life);
        });
    assert(!success && !detector && !tracker);
    assert(tracker_creations == 0);
    assert(life.detectors == 0 && life.trackers == 0);
    assert(life.detector_destructions == 2 && life.tracker_destructions == 1);
}

#if defined(__cpp_exceptions) || defined(__EXCEPTIONS)
void exceptions_never_publish_partial_pair() {
    for (int failure_stage : {0, 1, 2}) {
        Lifetime life;
        auto detector = std::make_unique<FakeDetector>(life);
        auto tracker = std::make_unique<FakeTracker>(life);
        bool caught = false;
        try {
            shelfpulse::replace_runtime_fail_closed(
                detector, tracker,
                [&] {
                    assert(!detector && !tracker);
                    assert(life.detectors == 0 && life.trackers == 0);
                    if (failure_stage == 0) throw std::runtime_error("synthetic factory failure");
                    return std::make_unique<FakeDetector>(life);
                },
                [&](FakeDetector& candidate) {
                    if (failure_stage == 1) throw std::runtime_error("synthetic load failure");
                    candidate.loaded = true;
                    return true;
                },
                [&] {
                    assert(!detector && !tracker);
                    if (failure_stage == 2) throw std::runtime_error("synthetic tracker failure");
                    return std::make_unique<FakeTracker>(life);
                });
        } catch (const std::runtime_error&) {
            caught = true;
        }
        assert(caught && !detector && !tracker);
        assert(life.detectors == 0 && life.trackers == 0);
        assert(life.detector_destructions == (failure_stage == 0 ? 1 : 2));
        assert(life.tracker_destructions == 1);
    }
}

#endif

void missing_factory_result_is_fail_closed() {
    for (bool missing_detector : {true, false}) {
        Lifetime life;
        std::unique_ptr<FakeDetector> detector;
        std::unique_ptr<FakeTracker> tracker;
        int loads = 0;
        int tracker_creations = 0;
        const bool success = shelfpulse::replace_runtime_fail_closed(
            detector, tracker,
            [&]() -> std::unique_ptr<FakeDetector> {
                if (missing_detector) return nullptr;
                return std::make_unique<FakeDetector>(life);
            },
            [&](FakeDetector& candidate) {
                ++loads;
                candidate.loaded = true;
                return true;
            },
            [&]() -> std::unique_ptr<FakeTracker> {
                ++tracker_creations;
                return nullptr;
            });
        assert(!success && !detector && !tracker);
        assert(loads == (missing_detector ? 0 : 1));
        assert(tracker_creations == (missing_detector ? 0 : 1));
        assert(life.detectors == 0 && life.trackers == 0);
    }
}

void backend_success_preserves_exact_objects_and_tracker() {
    Lifetime life;
    auto detector = std::make_unique<FakeDetector>(life);
    auto tracker = std::make_unique<FakeTracker>(life);
    detector->loaded = true;
    const auto* original_detector = detector.get();
    const auto* original_tracker = tracker.get();
    int reloads = 0;
    const bool success = shelfpulse::reload_runtime_fail_closed(
        detector, tracker, [&](FakeDetector& current) {
            ++reloads;
            assert(&current == original_detector && tracker.get() == original_tracker);
            assert(life.detectors == 1 && life.trackers == 1);
            current.loaded = true;
            return true;
        });
    assert(success && reloads == 1);
    assert(detector.get() == original_detector && tracker.get() == original_tracker);
    assert(detector->loaded);
    assert(life.detectors == 1 && life.trackers == 1);
    assert(life.detector_destructions == 0 && life.tracker_destructions == 0);
}

void backend_returned_failure_retires_partially_reloaded_pair() {
    Lifetime life;
    auto detector = std::make_unique<FakeDetector>(life);
    auto tracker = std::make_unique<FakeTracker>(life);
    detector->loaded = true;
    int reloads = 0;
    const bool success = shelfpulse::reload_runtime_fail_closed(
        detector, tracker, [&](FakeDetector& current) {
            ++reloads;
            current.loaded = false; // formerly ready, now partially reloaded
            return false;
        });
    assert(!success && reloads == 1 && !detector && !tracker);
    assert(life.detectors == 0 && life.trackers == 0);
    assert(life.detector_destructions == 1 && life.tracker_destructions == 1);
    // An unavailable pair must not retry its former backend.
    const bool retried = shelfpulse::reload_runtime_fail_closed(
        detector, tracker, [&](FakeDetector&) { ++reloads; return true; });
    assert(!retried && reloads == 1);
}

void backend_incomplete_pair_never_reloads() {
    for (int existing : {0, 1, 2}) {
        Lifetime life;
        std::unique_ptr<FakeDetector> detector;
        std::unique_ptr<FakeTracker> tracker;
        if (existing == 1) detector = std::make_unique<FakeDetector>(life);
        if (existing == 2) tracker = std::make_unique<FakeTracker>(life);
        int reloads = 0;
        const bool success = shelfpulse::reload_runtime_fail_closed(
            detector, tracker, [&](FakeDetector&) { ++reloads; return true; });
        assert(!success && reloads == 0 && !detector && !tracker);
        assert(life.detectors == 0 && life.trackers == 0);
        assert(life.detector_destructions == (existing == 1 ? 1 : 0));
        assert(life.tracker_destructions == (existing == 2 ? 1 : 0));
    }
}

#if defined(__cpp_exceptions) || defined(__EXCEPTIONS)
void backend_exception_retires_partially_reloaded_pair() {
    Lifetime life;
    auto detector = std::make_unique<FakeDetector>(life);
    auto tracker = std::make_unique<FakeTracker>(life);
    detector->loaded = true;
    bool caught = false;
    try {
        shelfpulse::reload_runtime_fail_closed(
            detector, tracker, [](FakeDetector& current) -> bool {
                current.loaded = false;
                throw std::runtime_error("synthetic backend reload failure");
            });
    } catch (const std::runtime_error&) {
        caught = true;
    }
    assert(caught && !detector && !tracker);
    assert(life.detectors == 0 && life.trackers == 0);
    assert(life.detector_destructions == 1 && life.tracker_destructions == 1);
}
#endif

} // namespace

int main() {
    success_retires_old_pair_and_publishes_complete_candidate();
    failed_load_reclaims_partial_candidate_without_creating_tracker();
    missing_factory_result_is_fail_closed();
    backend_success_preserves_exact_objects_and_tracker();
    backend_returned_failure_retires_partially_reloaded_pair();
    backend_incomplete_pair_never_reloads();
#if defined(__cpp_exceptions) || defined(__EXCEPTIONS)
    exceptions_never_publish_partial_pair();
    backend_exception_retires_partially_reloaded_pair();
    std::cout << "Native candidate ownership: exception-enabled success, false, exceptions and null factories passed\n";
    std::cout << "Native backend reload ownership: same pair on success, false, incomplete pair and exceptions passed\n";
#else
    std::cout << "Native candidate ownership: no-exceptions success, false and null factories passed\n";
    std::cout << "Native backend reload ownership: same pair on success, false and incomplete pair passed (no-exceptions)\n";
#endif
}
