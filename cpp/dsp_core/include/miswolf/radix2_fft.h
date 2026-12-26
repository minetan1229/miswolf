#ifndef MISWOLF_RADIX2_FFT_H
#define MISWOLF_RADIX2_FFT_H

#include <cstddef>
#include <cstdint>
#include <vector>

namespace miswolf {

// In-house MIT Radix-2 Cooley-Tukey FFT/IFFT (zero external FFT dependencies).
// Preallocates all twiddle and bit-reversal tables in init(); forward()/inverse() allocate nothing.
class Radix2Fft {
public:
    Radix2Fft() = default;
    explicit Radix2Fft(size_t n);

    void init(size_t n);
    size_t size() const noexcept { return n_; }

    // In-place complex FFT: real[n], imag[n].
    void forward_complex(float* real, float* imag) const noexcept;

    // In-place inverse complex FFT with 1/N normalization.
    void inverse_complex(float* real, float* imag) const noexcept;

    // Real input (length n) -> complex spectrum (real[n], imag[n]).
    void forward_real(const float* input, float* real_out, float* imag_out) const noexcept;

private:
    void transform_in_place(float* real, float* imag, bool inverse) const noexcept;

    size_t n_ = 0;
    uint32_t log2_n_ = 0;
    std::vector<uint32_t> bit_rev_;
    std::vector<float> cos_table_;
    std::vector<float> sin_table_;
};

}  // namespace miswolf

#endif  // MISWOLF_RADIX2_FFT_H
