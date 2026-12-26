#include "miswolf/radix2_fft.h"

#include <cmath>
#include <cstring>

namespace miswolf {
namespace {
constexpr double kTwoPi = 6.283185307179586476925286766559;
}

Radix2Fft::Radix2Fft(size_t n) {
    init(n);
}

void Radix2Fft::init(size_t n) {
    if (n == 0 || (n & (n - 1)) != 0) {
        n_ = 0;
        log2_n_ = 0;
        bit_rev_.clear();
        cos_table_.clear();
        sin_table_.clear();
        return;
    }
    n_ = n;
    log2_n_ = 0;
    for (size_t tmp = n; tmp > 1; tmp >>= 1) {
        ++log2_n_;
    }

    bit_rev_.resize(n_);
    for (size_t i = 0; i < n_; ++i) {
        uint32_t rev = 0;
        uint32_t x = static_cast<uint32_t>(i);
        for (uint32_t b = 0; b < log2_n_; ++b) {
            rev = (rev << 1u) | (x & 1u);
            x >>= 1u;
        }
        bit_rev_[i] = rev;
    }

    const size_t half = n_ / 2;
    cos_table_.resize(half);
    sin_table_.resize(half);
    for (size_t k = 0; k < half; ++k) {
        const double angle = -kTwoPi * static_cast<double>(k) / static_cast<double>(n_);
        cos_table_[k] = static_cast<float>(std::cos(angle));
        sin_table_[k] = static_cast<float>(std::sin(angle));
    }
}

void Radix2Fft::transform_in_place(float* real, float* imag, bool inverse) const noexcept {
    if (n_ == 0 || real == nullptr || imag == nullptr) {
        return;
    }
    for (size_t i = 0; i < n_; ++i) {
        const uint32_t j = bit_rev_[i];
        if (i < j) {
            const float tr = real[i];
            real[i] = real[j];
            real[j] = tr;
            const float ti = imag[i];
            imag[i] = imag[j];
            imag[j] = ti;
        }
    }

    const float sin_sign = inverse ? -1.0f : 1.0f;
    for (size_t len = 2; len <= n_; len <<= 1) {
        const size_t half_len = len >> 1;
        const size_t step = n_ / len;
        for (size_t i = 0; i < n_; i += len) {
            size_t tw_idx = 0;
            for (size_t j = 0; j < half_len; ++j) {
                const float wr = cos_table_[tw_idx];
                const float wi = sin_sign * sin_table_[tw_idx];
                const size_t u = i + j;
                const size_t v = u + half_len;
                const float vr = real[v] * wr - imag[v] * wi;
                const float vi = real[v] * wi + imag[v] * wr;
                const float ur = real[u];
                const float ui = imag[u];
                real[u] = ur + vr;
                imag[u] = ui + vi;
                real[v] = ur - vr;
                imag[v] = ui - vi;
                tw_idx += step;
            }
        }
    }

    if (inverse) {
        const float inv_n = 1.0f / static_cast<float>(n_);
        for (size_t i = 0; i < n_; ++i) {
            real[i] *= inv_n;
            imag[i] *= inv_n;
        }
    }
}

void Radix2Fft::forward_complex(float* real, float* imag) const noexcept {
    transform_in_place(real, imag, false);
}

void Radix2Fft::inverse_complex(float* real, float* imag) const noexcept {
    transform_in_place(real, imag, true);
}

void Radix2Fft::forward_real(const float* input, float* real_out, float* imag_out) const noexcept {
    if (n_ == 0 || input == nullptr || real_out == nullptr || imag_out == nullptr) {
        return;
    }
    std::memcpy(real_out, input, n_ * sizeof(float));
    std::memset(imag_out, 0, n_ * sizeof(float));
    transform_in_place(real_out, imag_out, false);
}

}  // namespace miswolf
