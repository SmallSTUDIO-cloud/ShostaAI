// SPDX-License-Identifier: Apache-2.0
//
// Shosta AI - Unicode plumbing for the JNI boundary (Prototype 002, P4/P5).
//
// Why this file exists (audit findings, Performance Investigation 001 -> P4):
//
//  1. JNI's NewStringUTF() / GetStringUTFChars() use *Modified* UTF-8 (MUTF-8),
//     which differs from standard UTF-8 for U+0000 and for EVERY character
//     outside the Basic Multilingual Plane (emoji, many CJK extensions,
//     musical symbols, math alphanumeric symbols, ...). llama.cpp produces and
//     consumes *standard* UTF-8 (llama_token_to_piece returns raw UTF-8 bytes).
//     Handing raw token bytes to NewStringUTF() is therefore a corruption /
//     crash path for any 4-byte character the model emits (e.g. an emoji), and
//     handing GetStringUTFChars() output straight to llama_tokenize corrupts
//     user-typed emoji (MUTF-8 surrogate-pair encoding is invalid UTF-8).
//
//  2. Token boundaries can split a multi-byte UTF-8 character across two
//     tokens. Decoding each token independently would replace the dangling
//     half with U+FFFD, corrupting the text. StreamDecoder holds the
//     incomplete tail until the next chunk arrives, so no sequence is ever
//     silently discarded.
//
// This header is deliberately free of Android/llama dependencies so the whole
// conversion layer is unit-testable on the host:
//   tests/native/utf8_stream_test.cpp  (run via scripts/run-native-tests.sh)
//
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace shosta {
namespace utf8 {

constexpr uint32_t kReplacement = 0xFFFDu;

// ---------------------------------------------------------------------------
// Code point <-> UTF-8/UTF-16 primitives
// ---------------------------------------------------------------------------

// Append a code point as UTF-16 (surrogate pair for > U+FFFF).
inline void append_utf16(std::u16string &out, uint32_t cp) {
    if (cp <= 0xFFFFu) {
        out.push_back(static_cast<char16_t>(cp));
    } else if (cp <= 0x10FFFFu) {
        const uint32_t v = cp - 0x10000u;
        out.push_back(static_cast<char16_t>(0xD800u + (v >> 10)));
        out.push_back(static_cast<char16_t>(0xDC00u + (v & 0x3FFu)));
    } else {
        out.push_back(static_cast<char16_t>(kReplacement));
    }
}

// Append a code point as standard UTF-8.
inline void append_utf8(std::string &out, uint32_t cp) {
    if (cp <= 0x7Fu) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FFu) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0xFFFFu) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0x10FFFFu) {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else {
        out.push_back(static_cast<char>(0xEFu));
        out.push_back(static_cast<char>(0xBFu));
        out.push_back(static_cast<char>(0xBDu)); // U+FFFD
    }
}

// ---------------------------------------------------------------------------
// Streaming standard-UTF-8 decoder (the heart of the fix)
// ---------------------------------------------------------------------------
//
// Feed arbitrary byte chunks (e.g. one llama.cpp token piece at a time);
// complete code points are emitted as UTF-16 immediately. A chunk boundary in
// the middle of a multi-byte character simply leaves bytes in `pending_`
// until the next append() or an explicit flush(). Invalid bytes and incomplete
// sequences at flush() time become VISIBLE U+FFFD replacements - they are
// never silently dropped.
//
class StreamDecoder {
public:
    void reset() {
        pending_.clear();
        need_ = 0;
    }
    bool has_pending() const { return need_ > 0; }
    size_t pending_bytes() const { return pending_.size(); }

    void append(const char *data, size_t len, std::u16string &out) {
        for (size_t i = 0; i < len; i++) {
            const uint8_t b = static_cast<uint8_t>(data[i]);
            if (need_ > 0) {
                if ((b & 0xC0u) == 0x80u) {
                    // Valid continuation byte.
                    pending_.push_back(b);
                    need_--;
                    if (need_ == 0) emit_sequence(out);
                } else {
                    // The sequence we were holding is broken: emit one U+FFFD
                    // for it, then re-process this byte as a fresh start.
                    out.push_back(static_cast<char16_t>(kReplacement));
                    pending_.clear();
                    need_ = 0;
                    i--; // for-loop i++ re-processes byte i
                }
                continue;
            }
            if (b < 0x80u) {
                out.push_back(static_cast<char16_t>(b)); // ASCII fast path
            } else if (b >= 0xC2u && b <= 0xDFu) {
                start_sequence(out, b, 1);
            } else if (b >= 0xE0u && b <= 0xEFu) {
                start_sequence(out, b, 2);
            } else if (b >= 0xF0u && b <= 0xF4u) {
                start_sequence(out, b, 3);
            } else {
                // 0x80..0xBF stray continuation, 0xC0/0xC1 overlong leads,
                // 0xF5..0xFF out of range: invalid start byte.
                out.push_back(static_cast<char16_t>(kReplacement));
            }
        }
    }

    // End of stream / end of turn: a still-incomplete sequence is a genuine
    // truncation; make it visible instead of discarding it.
    void flush(std::u16string &out) {
        if (need_ > 0) {
            out.push_back(static_cast<char16_t>(kReplacement));
            pending_.clear();
            need_ = 0;
        }
    }

private:
    void start_sequence(std::u16string & /*out*/, uint8_t lead, int extra) {
        pending_.clear();
        pending_.push_back(lead);
        need_ = extra;
    }

    void emit_sequence(std::u16string &out) {
        // pending_ holds one complete, syntactically-valid sequence.
        const size_t n = pending_.size();
        uint32_t cp;
        if (n == 2) {
            cp = ((pending_[0] & 0x1Fu) << 6) | (pending_[1] & 0x3Fu);
            if (cp < 0x80u) cp = kReplacement; // overlong (lead C2+ cannot be, kept for safety)
        } else if (n == 3) {
            cp = ((pending_[0] & 0x0Fu) << 12) |
                 ((pending_[1] & 0x3Fu) << 6) |
                 (pending_[2] & 0x3Fu);
            if (cp < 0x800u) cp = kReplacement;                       // overlong (E0 80 80)
            if (cp >= 0xD800u && cp <= 0xDFFFu) cp = kReplacement;    // surrogate (ED A0 80)
        } else { // n == 4
            cp = ((pending_[0] & 0x07u) << 18) |
                 ((pending_[1] & 0x3Fu) << 12) |
                 ((pending_[2] & 0x3Fu) << 6) |
                 (pending_[3] & 0x3Fu);
            if (cp < 0x10000u || cp > 0x10FFFFu) cp = kReplacement;   // overlong / too large
        }
        append_utf16(out, cp);
        pending_.clear();
        need_ = 0;
    }

    std::vector<uint8_t> pending_; // at most 3 continuation bytes
    int need_ = 0;                 // continuation bytes still expected
};

// One-shot standard UTF-8 -> UTF-16 (invalid bytes -> U+FFFD).
inline std::u16string to_utf16(const char *data, size_t len) {
    StreamDecoder dec;
    std::u16string out;
    dec.append(data, len, out);
    dec.flush(out);
    return out;
}

// ---------------------------------------------------------------------------
// Modified UTF-8 (JNI) <-> standard UTF-8
// ---------------------------------------------------------------------------
//
// MUTF-8 rules (JNI spec):
//   * U+0000            -> 0xC0 0x80
//   * U+0001..U+007F    -> 1 byte
//   * U+0080..U+07FF    -> 2 bytes        (same as UTF-8)
//   * U+0800..U+FFFF    -> 3 bytes        (same as UTF-8, EXCEPT surrogates)
//   * Surrogates D800..DFFF -> each as its own 3-byte sequence (ED xx xx)
//   * U+10000..U+10FFFF -> encoded as the UTF-16 surrogate PAIR, i.e. two
//                          3-byte sequences (never a 4-byte sequence).
//

// Decode ONE code point from a standard-UTF-8 or MUTF-8 stream at `i`.
// Returns false on truncation/invalid input (caller emits U+FFFD).
// Handles: 1-3 byte forms, 4-byte forms (lenient for MUTF-8 input), and
// MUTF-8 surrogate pairs (ED A0..AF xx + ED B0..BF xx).
inline bool decode_one(const char *d, size_t len, size_t &i, uint32_t &cp) {
    const uint8_t b = static_cast<uint8_t>(d[i]);
    if (b < 0x80u) { cp = b; i += 1; return true; }
    if ((b & 0xE0u) == 0xC0u) {
        if (i + 1 >= len) return false;
        const uint8_t b1 = static_cast<uint8_t>(d[i + 1]);
        if ((b1 & 0xC0u) != 0x80u) return false;
        const uint32_t v = ((b & 0x1Fu) << 6) | (b1 & 0x3Fu);
        if (v == 0u) { cp = 0u; i += 2; return true; }      // MUTF-8 NUL (C0 80)
        if (v < 0x80u) return false;                        // overlong
        cp = v; i += 2; return true;
    }
    if ((b & 0xF0u) == 0xE0u) {
        if (i + 2 >= len) return false;
        const uint8_t b1 = static_cast<uint8_t>(d[i + 1]);
        const uint8_t b2 = static_cast<uint8_t>(d[i + 2]);
        if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u) return false;
        const uint32_t v = ((b & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
        if (b == 0xEDu && b1 >= 0xA0u && b1 <= 0xBFu) {
            // Surrogate half (MUTF-8 only; invalid in strict UTF-8).
            if (b1 <= 0xAFu) {
                // High surrogate U+D800..U+DBFF: a low surrogate must follow.
                if (i + 5 >= len) return false;
                const uint8_t c1 = static_cast<uint8_t>(d[i + 3]);
                const uint8_t c2 = static_cast<uint8_t>(d[i + 4]);
                const uint8_t c3 = static_cast<uint8_t>(d[i + 5]);
                if (c1 != 0xEDu || (c2 & 0xC0u) != 0x80u || (c3 & 0xC0u) != 0x80u ||
                    c2 < 0xB0u || c2 > 0xBFu) {
                    return false; // lone/unpaired high surrogate
                }
                const uint32_t lo = ((c1 & 0x0Fu) << 12) | ((c2 & 0x3Fu) << 6) | (c3 & 0x3Fu);
                cp = 0x10000u + ((v - 0xD800u) << 10) + (lo - 0xDC00u);
                i += 6;
                return true;
            }
            return false; // lone low surrogate
        }
        if (v < 0x800u) return false;                       // overlong
        cp = v; i += 3; return true;
    }
    if ((b & 0xF8u) == 0xF0u) {
        // 4-byte form: invalid in strict MUTF-8 but accepted leniently so we
        // never lose data if a provider hands us standard UTF-8 anyway.
        if (i + 3 >= len) return false;
        const uint8_t b1 = static_cast<uint8_t>(d[i + 1]);
        const uint8_t b2 = static_cast<uint8_t>(d[i + 2]);
        const uint8_t b3 = static_cast<uint8_t>(d[i + 3]);
        if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u || (b3 & 0xC0u) != 0x80u) return false;
        const uint32_t v = ((b & 0x07u) << 18) | ((b1 & 0x3Fu) << 12) |
                           ((b2 & 0x3Fu) << 6) | (b3 & 0x3Fu);
        if (v < 0x10000u || v > 0x10FFFFu) return false;    // overlong / too large
        cp = v; i += 4; return true;
    }
    return false; // stray continuation or invalid lead (0xF8..0xFF)
}

// Declared length of the sequence started by lead byte b (UTF-8/MUTF-8).
inline size_t seq_length(uint8_t b) {
    if (b < 0x80u) return 1;
    if (b >= 0xC0u && b <= 0xDFu) return 2;
    if (b >= 0xE0u && b <= 0xEFu) return 3;
    if (b >= 0xF0u && b <= 0xF7u) return 4;
    return 1; // stray continuation byte: treat as a single invalid byte
}

// True if bytes i+1 .. i+n-1 exist and are all valid continuation bytes.
inline bool continuations_ok(const char *d, size_t len, size_t i, size_t n) {
    if (i + n > len) return false;
    for (size_t k = i + 1; k < i + n; k++) {
        if ((static_cast<uint8_t>(d[k]) & 0xC0u) != 0x80u) return false;
    }
    return true;
}

// MUTF-8 (JNI GetStringUTFChars output) -> standard UTF-8.
// Invalid/truncated input becomes U+FFFD; nothing is silently dropped.
inline std::string mutf8_to_utf8(const char *data, size_t len) {
    std::string out;
    out.reserve(len);
    size_t i = 0;
    while (i < len) {
        uint32_t cp;
        if (!decode_one(data, len, i, cp)) {
            append_utf8(out, kReplacement);
            // A syntactically complete but semantically invalid sequence
            // (lone surrogate, overlong, out-of-range) becomes ONE U+FFFD;
            // a sequence broken by a bad/missing continuation byte is
            // replaced per byte so no valid character is ever swallowed.
            const size_t n = seq_length(static_cast<uint8_t>(data[i]));
            i += (n > 1 && continuations_ok(data, len, i, n)) ? n : 1;
            continue;
        }
        append_utf8(out, cp);
    }
    return out;
}

// Standard UTF-8 -> MUTF-8 (for ThrowNew(), which also takes MUTF-8).
inline std::string utf8_to_mutf8(const std::string &in) {
    std::string out;
    out.reserve(in.size());
    size_t i = 0;
    while (i < in.size()) {
        uint32_t cp;
        size_t mark = i;
        if (!decode_one(in.c_str(), in.size(), i, cp)) {
            append_utf8(out, kReplacement);
            const size_t n = seq_length(static_cast<uint8_t>(in[mark]));
            i = mark + ((n > 1 && continuations_ok(in.c_str(), in.size(), mark, n)) ? n : 1);
            continue;
        }
        if (cp == 0u) {
            out.push_back(static_cast<char>(0xC0));
            out.push_back(static_cast<char>(0x80));
        } else if (cp > 0xFFFFu) {
            const uint32_t v = cp - 0x10000u;
            const uint32_t hi = 0xD800u + (v >> 10);
            const uint32_t lo = 0xDC00u + (v & 0x3FFu);
            for (uint32_t s : {hi, lo}) {
                out.push_back(static_cast<char>(0xE0u | (s >> 12)));
                out.push_back(static_cast<char>(0x80u | ((s >> 6) & 0x3Fu)));
                out.push_back(static_cast<char>(0x80u | (s & 0x3Fu)));
            }
        } else {
            append_utf8(out, cp); // BMP: identical in UTF-8 and MUTF-8
        }
    }
    return out;
}

} // namespace utf8
} // namespace shosta