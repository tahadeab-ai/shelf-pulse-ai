#pragma once

#include "bytetrack_wrapper.h"

namespace shelfpulse {

// Independent identities, frame counters and reset scopes for the two capture sources.
// JNI serializes access alongside model execution with the existing engine mutex.
class WorkflowTrackers {
public:
    ByteTrackWrapper& live() { return live_; }
    ByteTrackWrapper& video() { return video_; }

private:
    ByteTrackWrapper live_{30, 60};
    ByteTrackWrapper video_{30, 60};
};

} // namespace shelfpulse
