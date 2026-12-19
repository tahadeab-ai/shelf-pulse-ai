#include "dev_subthreshold_rows.h"

#include <cassert>
#include <limits>

int main() {
    using shelfpulse::dev::SubthresholdRows;
    SubthresholdRows<3> rows(.25f);
    rows.observe(2, .10f);
    rows.observe(4, .249f);
    rows.observe(3, .24f);
    rows.observe(1, .24f);
    rows.observe(0, .25f);
    rows.observe(8, .4f);
    rows.observe(9, std::numeric_limits<float>::quiet_NaN());
    rows.observe(10, -1.f);
    rows.observe(11, .20f);
    assert(rows.size() == 3);
    assert(rows.at(0).row == 4);
    assert(rows.at(1).row == 1);
    assert(rows.at(2).row == 3);
    SubthresholdRows<1> lone(.25f);
    lone.observe(9, .01f);
    lone.observe(8, .01f);
    assert(lone.size() == 1 && lone.at(0).row == 8);
    SubthresholdRows<1> none(.25f);
    none.observe(0, .25f);
    assert(none.size() == 0);
}
