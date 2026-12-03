#!/usr/bin/env python3
"""Exercise the decoder's production scratch frames and RGBA conversion against the pinned FFmpeg on the host."""

import argparse
import os
import platform
from pathlib import Path
import re
import subprocess
import tempfile

if __package__:
    from .prepare_media_decoder import extract_source, fetch, load_lock
else:
    from prepare_media_decoder import extract_source, fetch, load_lock


ROOT = Path(__file__).resolve().parents[1]

HEADERS = r"""
#undef NDEBUG
#include <array>
#include <cassert>
#include <cstddef>
#include <cstdlib>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <algorithm>
#include <iterator>
#include <utility>

extern "C" {
#include <libavutil/avutil.h>
#include <libavutil/frame.h>
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>
}

void check(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}
"""

REPLAY = r"""
/**
 * Check every plane is present, wide enough and ends before the next plane (FFmpeg 9.0.2 packs all
 * planes in order into buf[0]), then write its last byte so ASan also rejects undersized storage.
 */
void touchLastRow(AVFrame* frame) {
    bool rgba = frame->format == AV_PIX_FMT_RGBA;
    int planes = rgba ? 1 : 3;
    assert(frame->buf[0] && !frame->buf[1] && !frame->data[planes]);
    const uint8_t* end = frame->buf[0]->data + frame->buf[0]->size;
    for (int plane = 0; plane < planes; ++plane) {
        int rows = plane == 0 || rgba ? frame->height : (frame->height + 1) / 2;
        int rowBytes = rgba ? frame->width * 4 : plane == 0 ? frame->width : (frame->width + 1) / 2;
        const uint8_t* start = frame->data[plane];
        const uint8_t* limit = plane + 1 < planes ? frame->data[plane + 1] : end;
        assert(start && frame->linesize[plane] >= rowBytes && start >= frame->buf[0]->data && limit > start);
        assert(int64_t(rows) * frame->linesize[plane] <= limit - start);
        frame->data[plane][int64_t(rows) * frame->linesize[plane] - 1] = 1;
    }
}

void replayScratchReuse() {
    AVFrame* slot = nullptr;
    auto* frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 120, 96, "allocate");
    assert(frame == slot && av_frame_is_writable(frame));
    auto* pixels = frame->buf[0];
    auto* chroma = frame->data[1];
    assert(chroma && reinterpret_cast<uintptr_t>(frame->data[0]) % kConversionAlignment == 0);
    frame->data[0][0] = 37;
    auto* sideData = av_frame_new_side_data(frame, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL, 8);
    assert(sideData);
    frame->color_trc = AVCOL_TRC_BT709;
    std::array<int, AV_NUM_DATA_POINTERS> strides{};
    std::copy(std::begin(frame->linesize), std::end(frame->linesize), strides.begin());

    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 120, 96, "reuse");
    assert(frame->buf[0] == pixels && frame->data[1] == chroma && frame->data[0][0] == 37);
    assert(std::equal(strides.begin(), strides.end(), std::begin(frame->linesize)) && strides[2] > 0);
    assert(frame->format == AV_PIX_FMT_YUV420P && frame->width == 120 && frame->height == 96);
    assert(frame->extended_data == frame->data && av_frame_is_writable(frame));
    touchLastRow(frame);
    assert(frame->nb_side_data == 0 && frame->color_trc == AVCOL_TRC_UNSPECIFIED);

    auto* held = av_buffer_ref(frame->buf[0]);
    assert(held && !av_frame_is_writable(frame));
    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 120, 96, "no alias");
    assert(frame->buf[0]->data != held->data && held->data[0] == 37 && av_frame_is_writable(frame));
    av_buffer_unref(&held);

    // Change one dimension at a time so each equality guard must force its own reallocation.
    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 320, 96, "widen");
    assert(frame->width == 320 && frame->height == 96 && frame->linesize[0] >= 320);
    touchLastRow(frame);
    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 320, 160, "heighten");
    assert(frame->width == 320 && frame->height == 160 && frame->linesize[0] >= 320);
    touchLastRow(frame);
    frame = prepareVideoScratch(slot, AV_PIX_FMT_YUV420P, 320, 161, "odd height");
    assert(frame->width == 320 && frame->height == 161);
    touchLastRow(frame);

    frame = prepareVideoScratch(slot, AV_PIX_FMT_RGBA, 320, 161, "change format");
    assert(frame->format == AV_PIX_FMT_RGBA && frame->linesize[0] >= 320 * 4 && !frame->data[1]);
    touchLastRow(frame);
    av_frame_free(&slot);
    assert(!slot);
}

struct FreeFrame {
    void operator()(AVFrame* frame) const { av_frame_free(&frame); }
};
using Frame = std::unique_ptr<AVFrame, FreeFrame>;

/** Saturated red in explicitly tagged limited-range BT.709 4:2:0: Y 63, Cb 102, Cr 240. */
Frame redBt709(int width, int height) {
    Frame frame(av_frame_alloc());
    assert(frame);
    frame->format = AV_PIX_FMT_YUV420P;
    frame->width = width;
    frame->height = height;
    assert(av_frame_get_buffer(frame.get(), 0) >= 0);
    const uint8_t values[] = {63, 102, 240};
    for (int plane = 0; plane < 3; ++plane) {
        int rows = plane == 0 ? height : (height + 1) / 2;
        int bytes = plane == 0 ? width : (width + 1) / 2;
        for (int row = 0; row < rows; ++row) {
            std::memset(frame->data[plane] + row * frame->linesize[plane], values[plane], bytes);
        }
    }
    frame->color_range = AVCOL_RANGE_MPEG;
    frame->colorspace = AVCOL_SPC_BT709;
    frame->color_primaries = AVCOL_PRI_BT709;
    frame->color_trc = AVCOL_TRC_BT709;
    frame->sample_aspect_ratio = {4, 3};
    return frame;
}

// Pinned FFmpeg 9.0.2 output for that red: retained BT.709 transfer, perceptual sRGB, and sRGB with light-level data.
constexpr std::array<int, 4> kBt709Red{255, 1, 0, 255};
constexpr std::array<int, 4> kSrgbRed{255, 27, 45, 255};
constexpr std::array<int, 4> kLightLevelSrgbRed{255, 25, 0, 255};

/**
 * Convert into an exact width * height * 4 heap buffer, so ASan rejects any write past the packed rows,
 * and require every pixel to match the expected colour.
 */
void expectPixels(ConversionFixture& conversion, const AVFrame* source, int width, int height, bool playbackColors,
                  const std::array<int, 4>& expected, const char* label) {
    auto out = std::make_unique<uint8_t[]>(size_t(width) * height * 4);
    conversion.playbackColors = playbackColors;
    convertToRgba(conversion, source, width, height, out.get());
    for (int pixel = 0; pixel < width * height; ++pixel) {
        const uint8_t* rgba = out.get() + int64_t(pixel) * 4;
        for (int channel = 0; channel < 4; ++channel) {
            if (std::abs(rgba[channel] - expected[channel]) > 2) {
                std::fprintf(stderr, "%s: pixel %d is %d,%d,%d,%d\n", label, pixel, rgba[0], rgba[1], rgba[2], rgba[3]);
                throw std::runtime_error("converted RGBA differs from the pinned colour");
            }
        }
    }
}

/** The RGBA scratch carries only the sRGB-or-BT.709 output encoding, never source side data. */
void expectRgbaOutput(const ConversionFixture& conversion, int width, int height,
                      AVColorTransferCharacteristic transfer) {
    const AVFrame* rgba = conversion.rgbaScratch;
    assert(rgba && rgba->format == AV_PIX_FMT_RGBA && rgba->width == width && rgba->height == height);
    assert(rgba->color_range == AVCOL_RANGE_JPEG && rgba->colorspace == AVCOL_SPC_RGB);
    assert(rgba->color_primaries == AVCOL_PRI_BT709 && rgba->color_trc == transfer);
    assert(rgba->nb_side_data == 0 && rgba->sample_aspect_ratio.num == 1 && rgba->sample_aspect_ratio.den == 1);
}

/** The downscale keeps the source encoding and colour properties at the target size. */
void expectScaledSource(const ConversionFixture& conversion, const AVFrame* source, int width, int height) {
    const AVFrame* scaled = conversion.scaledScratch;
    assert(scaled && scaled->format == source->format && scaled->width == width && scaled->height == height);
    assert(scaled->color_range == source->color_range && scaled->colorspace == source->colorspace);
    assert(scaled->color_primaries == source->color_primaries && scaled->color_trc == source->color_trc);
    assert(scaled->nb_side_data == source->nb_side_data);
    assert(scaled->sample_aspect_ratio.num == 1 && scaled->sample_aspect_ratio.den == 1);
}

void expectPackedRows(ConversionFixture& conversion, AVFrame* source) {
    const int width = source->width, height = source->height;
    const size_t rowBytes = size_t(width) * 4;
    // Alternate source luma so repeating one scratch row cannot pass the packed-output check.
    for (int row = 1; row < height; row += 2) {
        std::memset(source->data[0] + row * source->linesize[0], 128, width);
    }
    auto out = std::make_unique<uint8_t[]>(rowBytes * height);
    conversion.playbackColors = true;
    convertToRgba(conversion, source, width, height, out.get());
    const auto* rgba = conversion.rgbaScratch;
    assert(size_t(rgba->linesize[0]) > rowBytes);
    assert(std::memcmp(rgba->data[0], rgba->data[0] + rgba->linesize[0], rowBytes) != 0);
    for (int row = 0; row < height; ++row) {
        assert(std::memcmp(out.get() + row * rowBytes,
                           rgba->data[0] + row * rgba->linesize[0], rowBytes) == 0);
    }
}

void replayConversion() {
    ConversionFixture conversion;
    // Odd width and height at source size: no scale context or scaled scratch, packed rows only.
    auto odd = redBt709(101, 75);
    expectPixels(conversion, odd.get(), 101, 75, false, kSrgbRed, "same size");
    expectRgbaOutput(conversion, 101, 75, AVCOL_TRC_IEC61966_2_1);
    assert(!conversion.scale && !conversion.scaledScratch && conversion.colors);
    expectPixels(conversion, odd.get(), 101, 75, true, kBt709Red, "same size playback");
    expectRgbaOutput(conversion, 101, 75, AVCOL_TRC_BT709);
    expectPackedRows(conversion, odd.get());

    // A 2x downscale relies on the scaled scratch keeping the source colour properties.
    auto large = redBt709(202, 150);
    expectPixels(conversion, large.get(), 101, 75, false, kSrgbRed, "downscale");
    expectScaledSource(conversion, large.get(), 101, 75);
    expectRgbaOutput(conversion, 101, 75, AVCOL_TRC_IEC61966_2_1);
    expectPixels(conversion, large.get(), 101, 75, true, kBt709Red, "downscale playback");
    expectRgbaOutput(conversion, 101, 75, AVCOL_TRC_BT709);

    // HDR side data stays on the source-encoded scratch, keeps the sRGB transfer and never reaches RGBA.
    auto light = redBt709(240, 160);
    auto* level = av_frame_new_side_data(light.get(), AV_FRAME_DATA_CONTENT_LIGHT_LEVEL, 8);
    assert(level);
    std::memset(level->data, 0, level->size);
    expectPixels(conversion, light.get(), 120, 80, true, kLightLevelSrgbRed, "light level");
    expectScaledSource(conversion, light.get(), 120, 80);
    assert(av_frame_get_side_data(conversion.scaledScratch, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL));
    expectRgbaOutput(conversion, 120, 80, AVCOL_TRC_IEC61966_2_1);
}

int main() {
    assert(avutil_version() == LIBAVUTIL_VERSION_INT && swscale_version() == LIBSWSCALE_VERSION_INT);
    replayScratchReuse();
    replayConversion();
}
"""


def replay_source():
    """Compile the decoder's conversion statements with only the session fields they use."""
    decoder = (ROOT / "native/media-decoder/media_decoder.cpp").read_text()
    alignment = re.search(r"^constexpr int kConversionAlignment = \d+;$", decoder, re.MULTILINE)
    if not alignment:
        raise ValueError("Missing decoder conversion alignment")

    # Use the same slot ownership and release code as the decoder's Session.
    session = decoder.index("struct Session {")
    fields_start = decoder.index("    SwsContext* scale", session)
    fields_end = decoder.index("    SwrContext* resample", fields_start)
    cleanup_start = decoder.index("    ~Session() {", fields_end)
    cleanup_start = decoder.index("\n", decoder.index("av_frame_free(&prerollVideo);", cleanup_start)) + 1
    cleanup_end = decoder.index("        swr_free(&resample);", cleanup_start)
    fixture = (
        "struct ConversionFixture {\n"
        "    bool playbackColors = false;\n"
        "    const int threads = 1;\n"
        + decoder[fields_start:fields_end]
        + "    ~ConversionFixture() {\n"
        + decoder[cleanup_start:cleanup_end]
        + "    }\n};\n"
    )

    helpers_start = decoder.index("SwsContext* dynamicScaler(")
    helpers_end = decoder.index("/** Convert one validated video frame", helpers_start)
    video = decoder.index("jlongArray video(", helpers_end)
    conversion_start = decoder.index("    const AVFrame* colorSource = frame;", video)
    conversion_end = decoder.index("    return longs(env,", conversion_start)
    # The fixture supplies the fitted dimensions and output buffer normally obtained through JNI.
    conversion = (
        "void convertToRgba(ConversionFixture& s, const AVFrame* frame, int width, int height, uint8_t* out) {\n"
        + decoder[conversion_start:conversion_end]
        + "}\n"
    )
    return "\n".join((HEADERS, alignment[0], fixture, decoder[helpers_start:helpers_end], conversion, REPLAY))


LIBRARIES = ("libswscale/libswscale.a", "libavutil/libavutil.a")


def build_pinned_ffmpeg(work: Path) -> Path:
    """Verify and build the host libswscale and libavutil needed by the replay."""
    pin = load_lock()["ffmpeg"]
    archive_dir = Path(os.environ.get("FFMPEG_ARCHIVE_DIR", "").strip() or work)
    archive_dir.mkdir(parents=True, exist_ok=True)
    archive = fetch(pin, archive_dir)
    ffmpeg = extract_source(archive, work, f"ffmpeg-{pin['version']}")
    subprocess.run(
        [
            "./configure",
            "--disable-everything",
            "--disable-all",
            "--enable-avutil",
            "--enable-swscale",
            "--disable-asm",
            "--disable-autodetect",
            "--disable-doc",
        ],
        cwd=ffmpeg,
        check=True,
    )
    subprocess.run(["make", "-j4", *LIBRARIES], cwd=ffmpeg, check=True)
    return ffmpeg


def main():
    """Compile and execute the replay with AddressSanitizer enabled."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "ffmpeg_source", nargs="?", type=Path,
        help="reuse a configured pinned FFmpeg tree with libswscale.a and libavutil.a built",
    )
    args = parser.parse_args()
    system_libraries = ["-framework", "CoreFoundation"] if platform.system() == "Darwin" else ["-pthread", "-lm"]
    with tempfile.TemporaryDirectory(prefix="media-video-scratch-") as temporary:
        work = Path(temporary)
        ffmpeg = args.ffmpeg_source.resolve() if args.ffmpeg_source else build_pinned_ffmpeg(work)
        libraries = [ffmpeg / library for library in LIBRARIES]
        for library in libraries:
            if not library.is_file():
                parser.error(f"Missing configured FFmpeg library: {library}")
        # Stage only libavutil and libswscale so the pinned headers win over any system copy, and the
        # FFmpeg root VERSION file cannot shadow the C++ <version> header.
        include = work / "include"
        include.mkdir()
        for directory in ("libavutil", "libswscale"):
            (include / directory).symlink_to(ffmpeg / directory, target_is_directory=True)
        for header in ("libavutil/avconfig.h", "libavutil/avutil.h", "libavutil/frame.h", "libavutil/pixfmt.h",
                       "libswscale/swscale.h"):
            if not (include / header).is_file():
                parser.error(f"Missing pinned FFmpeg header: {header}")
        source = work / "video_scratch.cpp"
        source.write_text(replay_source())
        binary = work / "video_scratch"
        subprocess.run(
            [
                os.environ.get("CXX", "clang++"),
                "-std=c++17",
                "-fsanitize=address",
                "-I",
                str(include),
                str(source),
                *map(str, libraries),
                *system_libraries,
                "-o",
                str(binary),
            ],
            check=True,
        )
        environment = dict(os.environ)
        if platform.system() == "Linux":
            # LeakSanitizer checks the decoder's conversion cleanup and the scratch slot teardown.
            environment["ASAN_OPTIONS"] = ":".join(filter(None, (environment.get("ASAN_OPTIONS"), "detect_leaks=1")))
        subprocess.run([str(binary)], check=True, env=environment)
    print("Video scratch reuse, metadata reset, writable ownership, resize, format change, RGBA conversion "
          "colours and output properties, packed rows and teardown passed.")


if __name__ == "__main__":
    main()
