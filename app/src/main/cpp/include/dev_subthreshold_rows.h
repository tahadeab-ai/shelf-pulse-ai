#pragma once

// Bounded helper for the x86_64 development diagnostic, never the production candidate queue.
#include <array>
#include <cmath>
#include <cstddef>

namespace shelfpulse::dev {

struct ScoreRow {
    int row;
    float score;
};

template <std::size_t K>
class SubthresholdRows {
    static_assert(K > 0);
public:
    explicit SubthresholdRows(float threshold) : threshold_(threshold) {}
    void observe(int row, float score) {
        if (row < 0 || !std::isfinite(score) || score < 0.f || !(score < threshold_)) return;
        std::size_t pos = 0;
        while (pos < size_ && before(rows_[pos], {row, score})) ++pos;
        if (pos == K) return;
        if (size_ < K) ++size_;
        for (std::size_t i = size_ - 1; i > pos; --i) rows_[i] = rows_[i - 1];
        rows_[pos] = {row, score};
    }
    std::size_t size() const { return size_; }
    const ScoreRow& at(std::size_t index) const { return rows_.at(index); }

private:
    static bool before(ScoreRow a, ScoreRow b) {
        return a.score > b.score || (a.score == b.score && a.row < b.row);
    }
    float threshold_;
    std::array<ScoreRow, K> rows_{};
    std::size_t size_ = 0;
};

} // namespace shelfpulse::dev
