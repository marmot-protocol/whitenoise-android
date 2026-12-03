#!/usr/bin/env python3
"""Exercise the decoder's production scratch-frame helpers against the pinned FFmpeg on the host."""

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
#include <cstdint>
#include <stdexcept>
#include <algorithm>
#include <iterator>
#include <utility>

extern "C" {
#include <libavutil/avutil.h>
#include <libavutil/frame.h>
#include <libavutil/pixfmt.h>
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

int main() {
    assert(avutil_version() == LIBAVUTIL_VERSION_INT);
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
"""


def replay_source():
    """Build a translation unit with the decoder's own helper bodies and alignment constant."""
    decoder = (ROOT / "native/media-decoder/media_decoder.cpp").read_text()
    alignment = re.search(r"^constexpr int kConversionAlignment = \d+;$", decoder, re.MULTILINE)
    if not alignment:
        raise ValueError("Missing decoder conversion alignment")
    start = decoder.index("void resetVideoScratchProperties(")
    end = decoder.index("/** Convert one validated video frame", start)
    return "\n".join((HEADERS, alignment[0], decoder[start:end], REPLAY))


def build_pinned_ffmpeg(work: Path) -> Path:
    """Verify and build the host libavutil needed by the replay."""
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
            "--disable-asm",
            "--disable-autodetect",
            "--disable-doc",
        ],
        cwd=ffmpeg,
        check=True,
    )
    subprocess.run(["make", "-j4", "libavutil/libavutil.a"], cwd=ffmpeg, check=True)
    return ffmpeg


def main():
    """Compile and execute the replay with AddressSanitizer enabled."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "ffmpeg_source", nargs="?", type=Path, help="reuse a configured pinned FFmpeg tree with libavutil.a built"
    )
    args = parser.parse_args()
    system_libraries = ["-framework", "CoreFoundation"] if platform.system() == "Darwin" else ["-pthread", "-lm"]
    with tempfile.TemporaryDirectory(prefix="media-video-scratch-") as temporary:
        work = Path(temporary)
        ffmpeg = args.ffmpeg_source.resolve() if args.ffmpeg_source else build_pinned_ffmpeg(work)
        library = ffmpeg / "libavutil/libavutil.a"
        if not library.is_file():
            parser.error(f"Missing configured FFmpeg library: {library}")
        # Stage only libavutil so the pinned headers win over any system copy, and the FFmpeg root
        # VERSION file cannot shadow the C++ <version> header.
        include = work / "include"
        include.mkdir()
        (include / "libavutil").symlink_to(ffmpeg / "libavutil", target_is_directory=True)
        for header in ("avconfig.h", "avutil.h", "frame.h", "pixfmt.h"):
            if not (include / "libavutil" / header).is_file():
                parser.error(f"Missing pinned FFmpeg header: libavutil/{header}")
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
                str(library),
                *system_libraries,
                "-o",
                str(binary),
            ],
            check=True,
        )
        subprocess.run([str(binary)], check=True)
    print("Video scratch reuse, metadata reset, writable ownership, resize and format change passed.")


if __name__ == "__main__":
    main()
