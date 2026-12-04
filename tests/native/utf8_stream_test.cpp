// SPDX-License-Identifier: Apache-2.0
//
// Host unit tests for app/src/main/cpp/utf8_stream.h (Prototype 002, P4).
// Run via scripts/run-native-tests.sh (also a CI job). No Android/llama deps.
//
// Covers the exact failure modes the JNI audit found:
//   * 4-byte UTF-8 (emoji) through NewStringUTF -> surrogate-pair UTF-16
//   * token-boundary splits of multi-byte characters (streaming decoder)
//   * MUTF-8 <-> UTF-8 conversion for GetStringUTFChars / ThrowNew
//   * invalid / truncated input -> visible U+FFFD, never silent loss
//
// Correctness strategy: an INDEPENDENT textbook reference decoder (below,
// valid-input only) cross-checks to_utf16() on a Unicode corpus, plus
// hand-computed known-value anchors, plus chunking invariance properties.
//
#include "utf8_stream.h"

#include <cstdio>
#include <string>
#include <vector>

static int g_failures = 0;
static int g_checks = 0;

static void check(bool ok, const char *what) {
    g_checks++;
    if (!ok) {
        g_failures++;
        std::printf("FAIL: %s\n", what);
    }
}

static void check_eq(const std::u16string &got, const std::u16string &want, const char *what) {
    g_checks++;
    if (got != want) {
        g_failures++;
        std::printf("FAIL: %s\n  got:  ", what);
        for (char16_t c : got) std::printf("%04X ", (unsigned)c);
        std::printf("\n  want: ");
        for (char16_t c : want) std::printf("%04X ", (unsigned)c);
        std::printf("\n");
    }
}

static void check_eq8(const std::string &got, const std::string &want, const char *what) {
    g_checks++;
    if (got != want) {
        g_failures++;
        std::printf("FAIL: %s\n  got:  ", what);
        for (unsigned char c : got) std::printf("%02X ", c);
        std::printf("\n  want: ");
        for (unsigned char c : want) std::printf("%02X ", c);
        std::printf("\n");
    }
}

using shosta::utf8::StreamDecoder;
using shosta::utf8::to_utf16;
using shosta::utf8::mutf8_to_utf8;
using shosta::utf8::utf8_to_mutf8;

// ---------------------------------------------------------------------------
// Independent reference decoder (textbook, valid UTF-8 input only) used to
// cross-check the production decoder. Written separately on purpose.
// ---------------------------------------------------------------------------
static std::u16string ref_decode_valid(const std::string &s) {
    std::u16string out;
    size_t i = 0;
    while (i < s.size()) {
        const unsigned char b = static_cast<unsigned char>(s[i]);
        uint32_t cp;
        int extra;
        if (b < 0x80)        { cp = b;        extra = 0; }
        else if (b < 0xC0)   { out.push_back(0xFFFD); i++; continue; } // stray cont.
        else if (b < 0xE0)   { cp = b & 0x1F; extra = 1; }
        else if (b < 0xF0)   { cp = b & 0x0F; extra = 2; }
        else                 { cp = b & 0x07; extra = 3; }
        i++;
        for (int k = 0; k < extra && i < s.size(); k++) {
            cp = (cp << 6) | (static_cast<unsigned char>(s[i]) & 0x3F);
            i++;
        }
        if (cp <= 0xFFFF) {
            out.push_back(static_cast<char16_t>(cp));
        } else {
            const uint32_t v = cp - 0x10000;
            out.push_back(static_cast<char16_t>(0xD800 + (v >> 10)));
            out.push_back(static_cast<char16_t>(0xDC00 + (v & 0x3FF)));
        }
    }
    return out;
}

// Decode a string one BYTE at a time (worst-case split) and concatenate.
static std::u16string decode_byte_at_a_time(const std::string &s) {
    StreamDecoder dec;
    std::u16string out;
    for (char c : s) {
        dec.append(&c, 1, out);
    }
    dec.flush(out);
    return out;
}

// Decode split at every possible boundary, pairwise.
static void check_split_invariant(const std::string &s, const char *what) {
    const std::u16string whole = to_utf16(s.data(), s.size());
    for (size_t k = 0; k <= s.size(); k++) {
        StreamDecoder dec;
        std::u16string out;
        dec.append(s.data(), k, out);
        dec.append(s.data() + k, s.size() - k, out);
        dec.flush(out);
        if (out != whole) { check(false, what); return; }
    }
    check(true, what);
}

int main() {
    // ------------------------------------------------------------------
    // 1. Known-value anchors (hand-computed code points)
    // ------------------------------------------------------------------
    {
        // "আ" = U+0986 (Bengali letter A) -> UTF-8 E0 B9 86 -> one UTF-16 unit.
        const std::string bengali_a = "\xE0\xA6\x86";
        check_eq(to_utf16(bengali_a.data(), bengali_a.size()), std::u16string(u"\u0986"),
                 "bengali AA -> U+0986");

        // "🚀" = U+1F680 -> F0 9F 9A 80 -> surrogate pair D83D DE80.
        const std::string rocket = "\xF0\x9F\x9A\x80";
        std::u16string want_rocket;
        want_rocket.push_back(static_cast<char16_t>(0xD83D));
        want_rocket.push_back(static_cast<char16_t>(0xDE80));
        check_eq(to_utf16(rocket.data(), rocket.size()), want_rocket,
                 "emoji rocket -> D83D DE80");

        // "مرحبا" = 0645 0631 062D 0628 0627.
        const std::string arabic =
            "\xD9\x85\xD8\xB1\xD8\xAD\xD8\xA8\xD8\xA7";
        check_eq(to_utf16(arabic.data(), arabic.size()),
                 std::u16string(u"\u0645\u0631\u062D\u0628\u0627"), "arabic marhaba");

        // Math symbols: U+2211, U+2260, U+2206 (3-byte BMP).
        const std::string math = "\xE2\x88\x91\xE2\x89\xA0\xE2\x88\x86";
        check_eq(to_utf16(math.data(), math.size()),
                 std::u16string(u"\u2211\u2260\u2206"), "math symbols");

        // ASCII with newline and an embedded NUL byte (length-based, not c_str).
        const std::string en("hello\nworld\x00!", 13);
        const auto e = to_utf16(en.data(), en.size());
        check(e.size() == 13 && e[5] == u'\n' && e[11] == 0, "ascii newline+NUL preserved");
    }

    // ------------------------------------------------------------------
    // 2. Corpus: production decoder == independent reference decoder,
    //    and chunking never changes the result.
    // ------------------------------------------------------------------
    {
        const std::vector<std::string> corpus = {
            "hello world",
            "আমি শোষ্টা AI",
            "مرحبا بالعالم",
            "🚀🤖💡🌍✨",
            "AI শোষ্টা 🤖 مرحبا ∑≠∆",
            "line1\nline2\r\nline3",
            "a\U0001D49F b",
            "𝐀𝐁𝐂",
            "x",
            "",
            "BanglaEnglish ৳৳ mixed 中文 Emoji 🎉🎉 end",
        };
        for (const auto &s : corpus) {
            const auto prod = to_utf16(s.data(), s.size());
            const auto ref = ref_decode_valid(s);
            check_eq(prod, ref, "production == reference decoder");
            check_eq(decode_byte_at_a_time(s), prod, "byte-at-a-time invariance");
            check_split_invariant(s, "split-at-every-boundary invariance");
        }
    }

    // ------------------------------------------------------------------
    // 3. Simulated token stream: one emoji split across three "tokens"
    //    (exactly what llama.cpp tokenization can produce).
    // ------------------------------------------------------------------
    {
        StreamDecoder dec;
        std::u16string out;
        const char t1[] = {(char)0xF0, (char)0x9F};
        const char t2[] = {(char)0x9A};
        const char t3[] = {(char)0x80, '!'};
        dec.append(t1, 2, out);
        check(out.empty(), "no output while emoji mid-sequence (token 1)");
        dec.append(t2, 1, out);
        check(out.empty(), "no output while emoji mid-sequence (token 2)");
        dec.append(t3, 2, out);
        std::u16string want_rocket2;
        want_rocket2.push_back(static_cast<char16_t>(0xD83D));
        want_rocket2.push_back(static_cast<char16_t>(0xDE80));
        want_rocket2.push_back(static_cast<char16_t>('!'));
        check_eq(out, want_rocket2, "emoji completed across tokens + bang");
        check(!dec.has_pending(), "no dangling state after completion");
    }

    // ------------------------------------------------------------------
    // 4. Invalid / truncated input -> visible U+FFFD, never silent loss
    // ------------------------------------------------------------------
    {
        const std::vector<std::string> bad = {
            "\xC0\xAF",         // overlong 2-byte
            "\xED\xA0\x80",     // encoded surrogate (invalid in UTF-8)
            "\xF0\x80\x80\x80", // overlong 4-byte
            "\xF5\x80\x80\x80", // beyond U+10FFFF
            "\x80\xBF",         // stray continuation bytes
            "\xC1\xBF",         // overlong lead C1
        };
        for (const auto &s : bad) {
            const auto u = to_utf16(s.data(), s.size());
            check(!u.empty(), "invalid input yields replacement (non-empty)");
            for (char16_t c : u) check(c == 0xFFFD, "invalid input -> only U+FFFD");
        }
        // Truncated 4-byte sequence at end of stream: flush() must report it.
        StreamDecoder dec;
        std::u16string out;
        const char trunc[] = {(char)0xF0, (char)0x9F, (char)0x9A};
        dec.append(trunc, 3, out);
        check(out.empty(), "truncation held, not emitted");
        check(dec.has_pending(), "truncation marked pending");
        dec.flush(out);
        check(out.size() == 1 && out[0] == 0xFFFD, "truncation flushed as U+FFFD");
        // Broken mid-sequence: dangling lead then ASCII -> one FFFD then the ASCII.
        StreamDecoder dec2;
        std::u16string out2;
        const char broken[] = {(char)0xE0, (char)0xA6, 'x'};
        dec2.append(broken, 3, out2);
        check(out2.size() == 2 && out2[0] == 0xFFFD && out2[1] == 'x',
              "broken sequence then ascii");
        // reset() clears state.
        dec2.reset();
        check(!dec2.has_pending(), "reset clears pending");
    }

    // ------------------------------------------------------------------
    // 5. MUTF-8 handling (the JNI side)
    // ------------------------------------------------------------------
    {
        // Rocket in MUTF-8: surrogate pair ED A0 BD | ED B8 80.
        const char mutf8_rocket[] = {(char)0xED, (char)0xA0, (char)0xBD,
                                     (char)0xED, (char)0xBA, (char)0x80};
        check_eq8(mutf8_to_utf8(mutf8_rocket, 6), "\xF0\x9F\x9A\x80", "mutf8 rocket -> utf8");

        // NUL in MUTF-8: C0 80 -> standard NUL.
        const char mutf8_nul[] = {(char)0xC0, (char)0x80};
        check_eq8(mutf8_to_utf8(mutf8_nul, 2), std::string("\0", 1), "mutf8 NUL -> utf8 NUL");

        // Bengali is identical in UTF-8 and MUTF-8 (BMP).
        const std::string bengali_a = "\xE0\xA6\x86";
        check_eq8(mutf8_to_utf8(bengali_a.data(), bengali_a.size()), bengali_a,
                  "bengali passthrough");

        // Lone high surrogate -> U+FFFD (EF BF BD), not silent loss.
        const char lone[] = {(char)0xED, (char)0xA0, (char)0x80};
        check_eq8(mutf8_to_utf8(lone, 3), "\xEF\xBF\xBD", "lone surrogate -> FFFD");

        // ED 80 80 is U+D000 (valid non-surrogate), must NOT be mangled.
        const char d000[] = {(char)0xED, (char)0x80, (char)0x80};
        check_eq8(mutf8_to_utf8(d000, 3), "\xED\x80\x80", "U+D000 passthrough");

        // Round-trip: utf8 -> mutf8 -> utf8 for a mixed corpus (incl. NUL).
        const std::vector<std::string> corpus = {
            "plain ascii",
            "আমি শোষ্টা",
            "مرحبا",
            "🚀🤖💡",
            std::string("nul\0inside", 10),
            "mixed AI শোষ্টা 🤖 ∑",
            "𝐀𝐁𝐂",
        };
        for (const auto &s : corpus) {
            const std::string m = utf8_to_mutf8(s);
            const std::string back = mutf8_to_utf8(m.data(), m.size());
            check_eq8(back, s, "utf8->mutf8->utf8 round-trip");
            // MUTF-8 of a BMP-only string must be byte-identical to UTF-8.
            bool all_bmp = true;
            for (unsigned char c : s) if (c >= 0xF0 || c == 0) all_bmp = false;
            if (all_bmp) check_eq8(m, s, "BMP-only mutf8 == utf8");
        }

        // utf8_to_mutf8 of invalid utf8 -> FFFD (never crashes / drops).
        const std::string bad = "\xC0\xAF rest";
        const std::string bm = utf8_to_mutf8(bad);
        check(bm.size() > 0 && bm.find('\xEF') != std::string::npos,
              "invalid utf8 -> mutf8 FFFD");
    }

    std::printf("\n%d checks, %d failures\n", g_checks, g_failures);
    return g_failures == 0 ? 0 : 1;
}