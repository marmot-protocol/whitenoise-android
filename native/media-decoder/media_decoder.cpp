#include <jni.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <limits>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>

// This filter stacks restrictions on Android's existing filter; it never replaces it.
#include <cstddef>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <pthread.h>
#include <sched.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include "seccomp_filter.h"

static_assert(__BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__, "media sandbox requires LE syscall arguments");
static_assert(offsetof(seccomp_data, nr) == 0 && offsetof(seccomp_data, arch) == 4 &&
              offsetof(seccomp_data, args) == 16 && sizeof(((seccomp_data*)nullptr)->args[0]) == 8,
              "seccomp syscall data layout changed");
static_assert(__NR_clone == kSandboxClone && __NR_clone3 == kSandboxClone3 &&
              __NR_execve == kSandboxExecve && __NR_execveat == kSandboxExecveat &&
              __NR_seccomp == kSandboxSeccomp, "NDK syscall numbers differ from the emitted filter");
static_assert((BPF_LD | BPF_W | BPF_ABS) == 0x20 && (BPF_JMP | BPF_JEQ | BPF_K) == 0x15 &&
              (BPF_JMP | BPF_JSET | BPF_K) == 0x45 && (BPF_ALU | BPF_AND | BPF_K) == 0x54 &&
              (BPF_RET | BPF_K) == 0x06, "classic BPF instruction encoding changed");
static_assert((CLONE_THREAD | CLONE_VM | CLONE_SIGHAND) == 0x10900, "NDK clone thread mask changed");
static_assert(SECCOMP_FILTER_FLAG_TSYNC == 1 && SECCOMP_SET_MODE_FILTER == 1 &&
              SECCOMP_RET_ALLOW == 0x7fff0000U && SECCOMP_RET_ERRNO == 0x00050000U &&
              SECCOMP_RET_KILL_PROCESS == 0x80000000U && EPERM == 1, "seccomp action ABI changed");
#if defined(__aarch64__)
static_assert(AUDIT_ARCH_AARCH64 == kSandboxAuditArch, "unexpected AArch64 audit architecture");
#elif defined(__arm__)
static_assert(AUDIT_ARCH_ARM == kSandboxAuditArch, "unexpected ARM audit architecture");
#elif defined(__i386__)
static_assert(AUDIT_ARCH_I386 == kSandboxAuditArch, "unexpected x86 audit architecture");
#elif defined(__x86_64__)
static_assert(AUDIT_ARCH_X86_64 == kSandboxAuditArch, "unexpected x86_64 audit architecture");
static_assert(__X32_SYSCALL_BIT == 0x40000000, "x32 syscall marker changed");
#endif
#ifdef __NR_fork
static_assert(__NR_fork == kSandboxFork, "NDK fork number differs from emitted filter");
#else
static_assert(kSandboxFork == -1, "missing NDK fork syscall declaration");
#endif
#ifdef __NR_vfork
static_assert(__NR_vfork == kSandboxVfork, "NDK vfork number differs from emitted filter");
#else
static_assert(kSandboxVfork == -1, "missing NDK vfork syscall declaration");
#endif

namespace {
std::atomic<bool> sandboxInstalled{false};
std::atomic<unsigned> diagnosticCalls{0};

/** Reserve one of the fixed diagnostic slots atomically; exhausted diagnostics cannot grow without bound. */
bool reserveDiagnosticCall() {
    unsigned calls = diagnosticCalls.load();
    while (calls < 8 && !diagnosticCalls.compare_exchange_weak(calls, calls + 1)) {}
    return calls < 8;
}

/** Install the reviewed seccomp filter for all existing threads; only an exact TSYNC success admits JNI loading. */
bool installProcessRestriction() {
    if (prctl(PR_SET_NO_NEW_PRIVS, 1L, 0L, 0L, 0L) != 0) return false;
    sock_fprog program{static_cast<unsigned short>(sizeof(kMediaProcessFilter) / sizeof(sock_filter)),
                       const_cast<sock_filter*>(kMediaProcessFilter)};
    // A positive offending TID is failure too. Never fall back to a thread-local filter.
    if (syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_TSYNC, &program) != 0) return false;
    sandboxInstalled.store(true, std::memory_order_release);
    return true;
}

/** Probe exec denial with null arguments so the diagnostic cannot execute another program. */
int deniedExecErrno() {
    errno = 0;
    const long result = syscall(__NR_execve, nullptr, nullptr, nullptr);
    return result == -1 ? errno : 0;
}

struct SandboxThreadStatus {
    long noNewPrivileges = -1;
    long mode = -1;
    long execErrno = -1;
};

/** Capture no-new-privileges, seccomp mode and harmless exec-denial results from the selected diagnostic thread. */
void* collectSandboxThreadStatus(void* opaque) {
    auto* status = static_cast<SandboxThreadStatus*>(opaque);
    status->noNewPrivileges = prctl(PR_GET_NO_NEW_PRIVS, 0L, 0L, 0L, 0L);
    status->mode = prctl(PR_GET_SECCOMP, 0L, 0L, 0L, 0L);
    status->execErrno = deniedExecErrno();
    return nullptr;
}
} // namespace

/** Refuse library loading unless the process-creation restriction was successfully synchronized across threads. */
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    return installProcessRestriction() ? JNI_VERSION_1_6 : JNI_ERR;
}

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/cpu.h>
#include <libavutil/dovi_meta.h>
#include <libavutil/pixdesc.h>
#include <libavutil/display.h>
#include <libavutil/imgutils.h>
#include <libavutil/mem.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

namespace {
constexpr int64_t kMaxSourceBytes = 512LL * 1024 * 1024;
constexpr int64_t kMaxPixels = 16777216;
constexpr int64_t kMaxSourcePixels = 200000000;
constexpr int kMaxDimension = 32768;
constexpr int64_t kMaxConversionPixels = 8388608;
constexpr int kConversionAlignment = 64;
constexpr int64_t kConversionPadding = 1024;
constexpr int kMaxSamples = 65536;
constexpr long kMaxWorkerThreads = 4;
constexpr size_t kMaxAllocation = 64U * 1024 * 1024;
constexpr int kIoBytes = 32768;
constexpr int kMaxReadSteps = 8192;
constexpr int64_t kCallMs = 1500;
// Preroll skipping always leaves this much of the call deadline for converting the returned frame.
constexpr int64_t kPrerollReserveMs = 1000;

/** Read the monotonic millisecond clock used by native parsing and conversion deadlines. */
int64_t monotonicMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

struct Failure : std::runtime_error {
    /** Retain the bounded worker failure marker for translation at the JNI boundary. */
    explicit Failure(const char* reason) : std::runtime_error(reason) {}
};

struct MalformedContainerRead : Failure {
    /**
     * Preserve the definite demuxer invalid-data category as the exact marker translated at the JNI read
     * boundary.
     */
    MalformedContainerRead() : Failure("media_container_read_invalid") {}
};

// Only a definite demuxer INVALIDDATA result attributes READ failure to container bytes.
/**
 * Classify only the demuxer invalid-data marker as a malformed-container read; other failures retain their
 * category.
 */
constexpr bool invalidContainerRead(int result) { return result == AVERROR_INVALIDDATA; }
static_assert(invalidContainerRead(AVERROR_INVALIDDATA) && !invalidContainerRead(AVERROR_EOF) &&
              !invalidContainerRead(AVERROR(EIO)) && !invalidContainerRead(AVERROR(ENOMEM)) &&
              !invalidContainerRead(AVERROR(ENOSYS)) && !invalidContainerRead(0),
              "container READ classification changed");

/** Raise the explicit worker failure marker when a required native precondition is not proven. */
void check(bool condition, const char* reason) {
    if (!condition) throw Failure(reason);
}

constexpr size_t kMaxQueuedBytes = 8U * 1024 * 1024;
constexpr size_t kMaxQueuedPackets = 512;
constexpr size_t kMaxReserveVideoFrames = 12;
constexpr size_t kMaxReserveVideoBytes = 40U * 1024 * 1024;
constexpr int64_t kReserveVideoWorkMs = 40;

// Charge copied packet data and referenced buffer view bytes retained by clone.
// Allocator bookkeeping is bounded separately by the packet limit.
/** Add retained queue bytes only after subtraction-based overflow and aggregate-budget checks. */
constexpr bool addRetainedBytes(size_t bytes, size_t& total) {
    if (total > kMaxQueuedBytes || bytes > kMaxQueuedBytes - total) return false;
    total += bytes;
    return true;
}

/** Count copied side data, padding, metadata and referenced buffer views before cloning a queued packet. */
constexpr bool packetRetainedBytes(const AVPacket& packet, size_t& total) {
    total = sizeof(AVPacket);
    if (packet.size < 0 || packet.side_data_elems < 0 ||
        packet.side_data_elems > AV_PKT_DATA_NB ||
        (packet.side_data_elems && !packet.side_data)) return false;
    if (packet.buf) {
        if (!addRetainedBytes(sizeof(AVBufferRef), total) ||
            !addRetainedBytes(packet.buf->size, total)) return false;
    } else {
        if (!addRetainedBytes(sizeof(AVBufferRef), total) ||
            !addRetainedBytes(static_cast<size_t>(packet.size), total) ||
            !addRetainedBytes(AV_INPUT_BUFFER_PADDING_SIZE, total)) return false;
    }
    if (packet.opaque_ref &&
        (!addRetainedBytes(sizeof(AVBufferRef), total) ||
         !addRetainedBytes(packet.opaque_ref->size, total))) return false;
    for (int i = 0; i < packet.side_data_elems; ++i) {
        if (!addRetainedBytes(sizeof(AVPacketSideData), total) ||
            !addRetainedBytes(packet.side_data[i].size, total) ||
            !addRetainedBytes(AV_INPUT_BUFFER_PADDING_SIZE, total)) return false;
    }
    return total <= kMaxQueuedBytes;
}

// These exercise the production accounting against the pinned FFmpeg structs in
// every CI native compilation; no independent model of the algorithm is used.
/**
 * Check production accounting at compile time with the pinned FFmpeg types; this is not device execution
 * evidence.
 */
constexpr bool packetRetentionRegression() {
    AVPacket packet{};
    AVPacketSideData side[2]{};
    size_t cost = 0;
    packet.side_data = side;
    packet.side_data_elems = 2;
    side[0].size = 1024;
    side[1].size = 2048;
    if (!packetRetainedBytes(packet, cost) ||
        cost != sizeof(AVPacket) + sizeof(AVBufferRef) +
                    2 * sizeof(AVPacketSideData) + 3072 + 3 * AV_INPUT_BUFFER_PADDING_SIZE) return false;
    size_t aggregate = kMaxQueuedBytes - cost;
    if (!addRetainedBytes(cost, aggregate) || addRetainedBytes(1, aggregate)) return false;
    side[1].size = std::numeric_limits<size_t>::max();
    if (packetRetainedBytes(packet, cost)) return false;
    packet.side_data_elems = 0;
    packet.size = -1;
    if (packetRetainedBytes(packet, cost)) return false;
    packet.size = 1;
    AVBufferRef buffer{};
    packet.buf = &buffer;
    buffer.size = kMaxQueuedBytes;
    if (packetRetainedBytes(packet, cost)) return false;
    buffer.size = 1024;
    packet.opaque_ref = &buffer;
    if (!packetRetainedBytes(packet, cost) ||
        cost != sizeof(AVPacket) + 2 * (sizeof(AVBufferRef) + 1024)) return false;
    packet.side_data_elems = 1;
    packet.side_data = nullptr;
    return !packetRetainedBytes(packet, cost);
}
static_assert(packetRetentionRegression(), "compressed packet retention accounting changed");

struct QueuedPacket {
    AVPacket* packet;
    size_t retainedBytes;
};

struct QueuedFrame {
    AVFrame* frame;
    size_t retainedBytes;
};

/** Charge buffer references, including shared storage and side data, to the optional video queue. */
bool reserveFrameBytes(const AVFrame& frame, size_t& total) {
    if (frame.nb_extended_buf != 0 || frame.hw_frames_ctx || frame.opaque_ref || frame.metadata ||
        frame.nb_side_data < 0 || frame.nb_side_data > 64) return false;

    total = sizeof(AVFrame) + sizeof(QueuedFrame);
    const auto charge = [&total](size_t bytes) {
        if (bytes > kMaxReserveVideoBytes - total) return false;
        total += bytes;
        return true;
    };
    const auto chargeBuffer = [&charge](const AVBufferRef* buffer) {
        return buffer && charge(sizeof(AVBufferRef)) && charge(buffer->size);
    };
    for (const auto* buffer : frame.buf) {
        if (buffer && !chargeBuffer(buffer)) return false;
    }
    for (int i = 0; i < frame.nb_side_data; ++i) {
        const auto* side = frame.side_data[i];
        if (side->metadata || !charge(sizeof(AVFrameSideData) + sizeof(AVFrameSideData*)) ||
            !chargeBuffer(side->buf)) return false;
    }
    return frame.buf[0] != nullptr;
}

struct Track {
    int index = -1;
    AVCodecContext* codec = nullptr;
    bool flushed = false;
    bool ended = false;
    bool hasFrame = false;
    AVFrame* frame = nullptr;
    std::deque<QueuedPacket> packets;
    std::deque<QueuedFrame> reserveFrames;
    size_t reserveFrameBytes = 0;

    AVFrame* pendingFrame() const {
        if (!reserveFrames.empty()) return reserveFrames.front().frame;
        return hasFrame ? frame : nullptr;
    }

    void consumeFrame() {
        if (reserveFrames.empty()) {
            av_frame_unref(frame);
            hasFrame = false;
        } else {
            auto& queued = reserveFrames.front();
            reserveFrameBytes -= queued.retainedBytes;
            av_frame_free(&queued.frame);
            reserveFrames.pop_front();
        }
    }

    void clearReservedFrames() {
        while (!reserveFrames.empty()) consumeFrame();
    }

    /** Free every retained packet and its exact decoded-frame/codec owners when this track retires. */
    ~Track() {
        clearReservedFrames();
        for (auto& queued : packets) av_packet_free(&queued.packet);
        av_frame_free(&frame);
        avcodec_free_context(&codec);
    }
};

/** Owns the reusable scaler contexts and aligned scratch frames of one session's video conversion. */
struct VideoConversion {
    SwsContext* scale = nullptr;
    SwsContext* colors = nullptr;
    AVFrame* scaledScratch = nullptr;
    AVFrame* rgbaScratch = nullptr;

    VideoConversion() = default;
    VideoConversion(const VideoConversion&) = delete;
    VideoConversion& operator=(const VideoConversion&) = delete;

    ~VideoConversion() {
        sws_free_context(&scale);
        sws_free_context(&colors);
        av_frame_free(&scaledScratch);
        av_frame_free(&rgbaScratch);
    }
};

struct Session {
    int fd = -1;
    int64_t offset = 0;
    int64_t length = 0;
    int64_t position = 0;
    int64_t deadline = 0;
    int edge = 0;
    bool playbackColors = false;
    // Explicit playback reads raise this before opening tracks; automatic posters and probes stay single-threaded.
    int threads = 1;
    AVFormatContext* format = nullptr;
    AVIOContext* io = nullptr;
    AVPacket* packet = nullptr;
    size_t queuedBytes = 0;
    size_t queuedPackets = 0;
    Track video;
    Track audio;
    bool inputEnded = false;
    bool modeChosen = false;
    bool wantVideo = false;
    bool wantAudio = false;
    VideoConversion conversion;
    SwrContext* resample = nullptr;
    AVChannelLayout resampleInput{};
    int resampleRate = 0;
    int resampleFormat = -1;
    int outputChannels = 0;
    int outputRate = 0;
    bool resampleDrained = false;
    int64_t lastAudioPts = 0;
    bool playbackAudioClock = false;
    int64_t playbackSeekTargetUs = 0;
    int64_t playbackAudioEndSample = 0;
    int64_t videoSkipBeforeUs = INT64_MIN;
    AVFrame* prerollVideo = nullptr;
    /** Release resampling, packet, demuxer, custom-I/O and duplicated descriptor resources for this exact session. */
    ~Session() {
        av_frame_free(&prerollVideo);
        swr_free(&resample);
        av_channel_layout_uninit(&resampleInput);
        av_packet_free(&packet);
        avformat_close_input(&format);
        if (io) {
            av_freep(&io->buffer);
            avio_context_free(&io);
        }
        if (fd >= 0) close(fd);
    }
};

std::mutex sessionMutex;
std::unique_ptr<Session> active;
int64_t activeHandle = 0;
uint64_t nextHandle = 1;

/** Stop native I/O when the selected session reaches its monotonic operation deadline. */
int interrupted(void* opaque) {
    return monotonicMs() >= static_cast<Session*>(opaque)->deadline;
}

/** Read only within the selected descriptor range, retrying interrupted reads without extending the deadline. */
int readSelected(void* opaque, uint8_t* destination, int count) {
    auto& s = *static_cast<Session*>(opaque);
    if (interrupted(&s)) return AVERROR_EXIT;
    if (count <= 0 || s.position < 0 || s.position > s.length) return AVERROR(EINVAL);
    const auto left = s.length - s.position;
    if (left == 0) return AVERROR_EOF;
    const auto wanted = static_cast<size_t>(std::min<int64_t>(count, left));
    ssize_t got;
    do {
        got = pread(s.fd, destination, wanted, s.offset + s.position);
    } while (got < 0 && errno == EINTR && !interrupted(&s));
    if (got < 0) return AVERROR(errno);
    if (got == 0) return AVERROR_EOF;
    s.position += got;
    return static_cast<int>(got);
}

/** Implement bounded virtual-file seeking with signed-overflow checks; no seek may escape the selected range. */
int64_t seekSelected(void* opaque, int64_t offset, int whence) {
    auto& s = *static_cast<Session*>(opaque);
    if (interrupted(&s)) return AVERROR_EXIT;
    if (whence == AVSEEK_SIZE) return s.length;
    whence &= ~AVSEEK_FORCE;
    int64_t base;
    if (whence == SEEK_SET) base = 0;
    else if (whence == SEEK_CUR) base = s.position;
    else if (whence == SEEK_END) base = s.length;
    else return AVERROR(EINVAL);
    if ((offset > 0 && base > std::numeric_limits<int64_t>::max() - offset) ||
        (offset < 0 && offset < -base)) return AVERROR(EINVAL);
    const auto selected = base + offset;
    if (selected < 0 || selected > s.length) return AVERROR(EINVAL);
    s.position = selected;
    return selected;
}

/** Reject every demuxer request to open a secondary resource instead of granting filesystem or network access. */
int refuseSecondary(AVFormatContext*, AVIOContext**, const char*, int, AVDictionary**) {
    return AVERROR(EACCES);
}

/** Admit only the reviewed software video codecs compiled into this worker. */
bool allowedVideo(AVCodecID id) {
    return id == AV_CODEC_ID_H264 || id == AV_CODEC_ID_HEVC || id == AV_CODEC_ID_VP8 ||
        id == AV_CODEC_ID_VP9 || id == AV_CODEC_ID_AV1;
}

/** Admit only the reviewed audio codecs and PCM sample encodings compiled into this worker. */
bool allowedAudio(AVCodecID id) {
    switch (id) {
        case AV_CODEC_ID_AAC: case AV_CODEC_ID_OPUS: case AV_CODEC_ID_VORBIS:
        case AV_CODEC_ID_MP3: case AV_CODEC_ID_FLAC: case AV_CODEC_ID_AMR_NB:
        case AV_CODEC_ID_AMR_WB: case AV_CODEC_ID_PCM_ALAW: case AV_CODEC_ID_PCM_MULAW:
        case AV_CODEC_ID_PCM_U8: case AV_CODEC_ID_PCM_S8:
        case AV_CODEC_ID_PCM_S16LE: case AV_CODEC_ID_PCM_S16BE:
        case AV_CODEC_ID_PCM_S24LE: case AV_CODEC_ID_PCM_S24BE:
        case AV_CODEC_ID_PCM_S32LE: case AV_CODEC_ID_PCM_S32BE:
        case AV_CODEC_ID_PCM_F32LE: case AV_CODEC_ID_PCM_F32BE:
        case AV_CODEC_ID_PCM_F64LE: case AV_CODEC_ID_PCM_F64BE: return true;
        default: return false;
    }
}

/** Bounded worker thread count for video decode and pixel conversion: online cores, at most four. */
int workerThreads() {
    const long online = sysconf(_SC_NPROCESSORS_ONLN);
    return int(std::clamp<long>(online, 1, kMaxWorkerThreads));
}

/** Resolve only a reviewed decoder, without opening it during stream selection. */
const AVCodec* reviewedDecoder(AVCodecID id, AVMediaType type) {
    if (!(type == AVMEDIA_TYPE_VIDEO ? allowedVideo(id) : allowedAudio(id))) return nullptr;
    return id == AV_CODEC_ID_AV1 ? avcodec_find_decoder_by_name("libdav1d") : avcodec_find_decoder(id);
}

bool selectableTrack(const AVStream& stream, AVMediaType type) {
    return stream.codecpar->codec_type == type &&
        !(type == AVMEDIA_TYPE_VIDEO && (stream.disposition & AV_DISPOSITION_ATTACHED_PIC));
}

/** Keep the preferred stream when supported; otherwise prefer a supported default, then the first supported track. */
void selectTrack(Session& s, Track& track, AVMediaType type) {
    const int best = av_find_best_stream(s.format, type, -1, -1, nullptr, 0);
    if (best >= 0 && selectableTrack(*s.format->streams[best], type)) {
        track.index = best; // Preserve explicit codec refusal if there is no supported alternative.
        if (reviewedDecoder(s.format->streams[best]->codecpar->codec_id, type)) return;
    }
    int fallback = -1;
    for (unsigned i = 0; i < s.format->nb_streams; ++i) {
        const auto& stream = *s.format->streams[i];
        if (!selectableTrack(stream, type) || !reviewedDecoder(stream.codecpar->codec_id, type)) continue;
        if (fallback < 0) fallback = static_cast<int>(i);
        if (stream.disposition & AV_DISPOSITION_DEFAULT) {
            fallback = static_cast<int>(i);
            break;
        }
    }
    if (fallback >= 0) track.index = fallback;
}

/** Open the selected bounded software decoder and validate its video/audio resource limits. */
void openTrack(Session& s, Track& track, AVMediaType type) {
    if (track.index < 0 || track.codec) return;
    auto* parameters = s.format->streams[track.index]->codecpar;
    check(type == AVMEDIA_TYPE_VIDEO ? allowedVideo(parameters->codec_id) : allowedAudio(parameters->codec_id),
          "unsupported_codec");
    const AVCodec* decoder = reviewedDecoder(parameters->codec_id, type);
    check(decoder, "unsupported_decoder");
    if (type == AVMEDIA_TYPE_VIDEO) {
        check(parameters->width > 0 && parameters->height > 0 && parameters->width <= kMaxDimension &&
              parameters->height <= kMaxDimension && int64_t(parameters->width) * parameters->height <= kMaxSourcePixels,
              "source_dimensions_refused");
        check(int64_t(parameters->width) * parameters->height <= kMaxPixels, "decode_surface_budget_refused");
    } else {
        check(parameters->sample_rate >= 8000 && parameters->sample_rate <= 96000 &&
              parameters->ch_layout.nb_channels > 0 && parameters->ch_layout.nb_channels <= 8,
              "audio_format_budget_refused");
    }
    track.codec = avcodec_alloc_context3(decoder);
    check(track.codec, "decoder_allocation_refused");
    check(avcodec_parameters_to_context(track.codec, parameters) >= 0, "invalid_codec_parameters");
    // Software video decode is the playback bottleneck: frame and slice threads keep 1080p/4K inside the frame
    // interval. Threads share this process and its seccomp filter; audio decoding stays single-threaded.
    const bool threaded = type == AVMEDIA_TYPE_VIDEO && s.threads > 1;
    track.codec->thread_count = threaded ? s.threads : 1;
    track.codec->thread_type = threaded ? FF_THREAD_FRAME | FF_THREAD_SLICE : 0;
    track.codec->max_pixels = kMaxPixels;
    track.codec->max_samples = kMaxSamples * 8LL;
    AVDictionary* options = nullptr;
    if (parameters->codec_id == AV_CODEC_ID_AV1) av_dict_set(&options, "max_frame_delay", "1", 0);
    const int opened = avcodec_open2(track.codec, decoder, &options);
    av_dict_free(&options);
    check(opened >= 0, "decoder_open_failed");
    track.frame = av_frame_alloc();
    check(track.frame, "track_frame_allocation_refused");
}

/** Resolve only the current opaque positive handle; stale handles cannot access a replacement session. */
Session& session(jlong handle) {
    check(active && handle > 0 && activeHandle == handle, "stale_media_session");
    active->deadline = monotonicMs() + kCallMs;
    return *active;
}

/** Copy a bounded scalar reply into a new JNI array owned by the caller. */
jlongArray longs(JNIEnv* env, std::initializer_list<jlong> values) {
    auto result = env->NewLongArray(static_cast<jsize>(values.size()));
    if (result) env->SetLongArrayRegion(result, 0, static_cast<jsize>(values.size()), values.begin());
    return result;
}

/** Translate the native failure marker into the Java exception boundary without returning a successful payload. */
void fail(JNIEnv* env, const char* message) {
    if (!env->ExceptionCheck()) {
        auto type = env->FindClass("java/io/IOException");
        if (type) env->ThrowNew(type, message);
    }
}

/** Map decoded timestamps to the selected source timeline while retaining explicit missing-timestamp handling. */
int64_t timestamp(Session& s, Track& track, AVFrame* frame) {
    if (frame->best_effort_timestamp == AV_NOPTS_VALUE) return 0;
    const auto time = av_rescale_q(frame->best_effort_timestamp, s.format->streams[track.index]->time_base, AV_TIME_BASE_Q);
    const int64_t origin = s.format->start_time == AV_NOPTS_VALUE ? 0 : s.format->start_time;
    check(!((origin > 0 && time < INT64_MIN + origin) || (origin < 0 && time > INT64_MAX + origin)),
          "media_timestamp_overflow");
    const int64_t relative = time - origin;
    check(relative >= -10000000LL && relative <= 86400000000LL, "media_timestamp_range_refused");
    return relative;
}

struct DisplayGeometry {
    int width;
    int height;
};

/** Validate dimensions and sample aspect ratio before deriving source display geometry. */
DisplayGeometry displayGeometry(Session& s, const AVFrame* frame) {
    auto* stream = s.format->streams[s.video.index];
    const int width = frame ? frame->width : stream->codecpar->width;
    const int height = frame ? frame->height : stream->codecpar->height;
    check(width > 0 && height > 0 && width <= kMaxDimension && height <= kMaxDimension &&
          int64_t(width) * height <= kMaxSourcePixels, "source_dimensions_refused");
    AVRational rawSar = stream->sample_aspect_ratio;
    if (rawSar.num == 0 && rawSar.den == 1) {
        rawSar = frame ? frame->sample_aspect_ratio : stream->codecpar->sample_aspect_ratio;
    }
    // FFmpeg normalizes malformed ratios into unknown. Reject the selected raw declaration before that step.
    check((rawSar.num == 0 && rawSar.den == 1) || (rawSar.num > 0 && rawSar.den > 0),
          "sample_aspect_ratio_refused");
    AVRational sar = av_guess_sample_aspect_ratio(s.format, stream, const_cast<AVFrame*>(frame));
    if (sar.num == 0 && sar.den == 1) sar = {1, 1};
    check(sar.num > 0 && sar.den > 0, "sample_aspect_ratio_refused");
    // Positive int32 SAR and admitted coded width keep this arithmetic inside int64.
    const int64_t displayWidth = (int64_t(width) * sar.num + sar.den / 2) / sar.den;
    check(displayWidth > 0 && displayWidth <= kMaxDimension &&
          displayWidth * height <= kMaxSourcePixels, "display_dimensions_refused");
    return {static_cast<int>(displayWidth), height};
}

/** Fit conversion dimensions to the pixel budget without cropping or changing the display aspect ratio. */
DisplayGeometry conversionGeometry(DisplayGeometry display, int edge) {
    const int longest = std::max(display.width, display.height);
    int low = 1, high = std::min(edge, longest);
    DisplayGeometry fitted{1, 1};
    // Search the bounded edge range. Preserve the complete display aspect, never crop to the budget.
    while (low <= high) {
        const int candidate = low + (high - low) / 2;
        const int width = std::max(1, int(int64_t(display.width) * candidate / longest));
        const int height = std::max(1, int(int64_t(display.height) * candidate / longest));
        const int64_t alignedWidth = (int64_t(width) + 63) / 64 * 64;
        const int64_t alignedHeight = (int64_t(height) + 31) / 32 * 32;
        // RGBA64 CMS intermediates need eight bytes/pixel. Include AVFrame plane padding and allocation guards.
        const int64_t footprint = alignedWidth * alignedHeight * 8 + kConversionPadding;
        if (int64_t(width) * height <= kMaxConversionPixels && footprint < int64_t(kMaxAllocation)) {
            fitted = {width, height};
            low = candidate + 1;
        } else {
            high = candidate - 1;
        }
    }
    return fitted;
}

/** Refuse color metadata outside the reviewed conversion policy before publishing output pixels. */
void validateVideoColor(Session& s, const AVFrame* frame) {
    check(sws_test_colorspace(frame->colorspace, 0) && sws_test_transfer(frame->color_trc, 0) &&
          sws_test_primaries(frame->color_primaries, 0), "unsupported_video_color_metadata");
    const bool hdr = frame->color_trc == AVCOL_TRC_SMPTE2084 || frame->color_trc == AVCOL_TRC_ARIB_STD_B67;
    const bool hdrMetadata = av_frame_get_side_data(frame, AV_FRAME_DATA_MASTERING_DISPLAY_METADATA) ||
                             av_frame_get_side_data(frame, AV_FRAME_DATA_DYNAMIC_HDR_PLUS);
    if (hdr || hdrMetadata) {
        check(frame->colorspace != AVCOL_SPC_UNSPECIFIED && frame->color_primaries != AVCOL_PRI_UNSPECIFIED &&
              frame->color_trc != AVCOL_TRC_UNSPECIFIED, "underspecified_hdr_color_metadata");
    }
    auto* parameters = s.format->streams[s.video.index]->codecpar;
    const auto* side = av_packet_side_data_get(parameters->coded_side_data, parameters->nb_coded_side_data,
                                               AV_PKT_DATA_DOVI_CONF);
    const bool doviFrame = av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_RPU_BUFFER) ||
                           av_frame_get_side_data(frame, AV_FRAME_DATA_DOVI_METADATA);
    if (side || doviFrame) {
        check(side && side->size >= sizeof(AVDOVIDecoderConfigurationRecord), "unsupported_dolby_vision_profile");
        const auto* config = reinterpret_cast<const AVDOVIDecoderConfigurationRecord*>(side->data);
        const bool pqBase = config->dv_bl_signal_compatibility_id == 1 && frame->color_trc == AVCOL_TRC_SMPTE2084;
        const bool hlgBase = config->dv_bl_signal_compatibility_id == 4 && frame->color_trc == AVCOL_TRC_ARIB_STD_B67;
        check(config->dv_profile == 8 && config->bl_present_flag && !config->el_present_flag &&
              (pqBase || hlgBase) && frame->colorspace == AVCOL_SPC_BT2020_NCL &&
              frame->color_primaries == AVCOL_PRI_BT2020, "unsupported_dolby_vision_profile");
        // Compatible profile-8 PQ/HLG base only: no Dolby Vision enhancement/RPU rendering claim.
    }
}

/** Create the reusable scaler context with the required bounded conversion and color-management configuration. */
SwsContext* dynamicScaler(SwsContext*& context, int threads) {
    if (!context) {
        context = sws_alloc_context();
        check(context, "pixel_context_allocation_refused");
        context->threads = threads;
        context->scaler = SWS_SCALE_BILINEAR;
        context->intent = SWS_INTENT_PERCEPTUAL;
        context->backends = SWS_BACKEND_STABLE;
    }
    return context;
}

/**
 * Reset per-frame color metadata and FFmpeg side data while retaining the aligned video allocation.
 * These slots contain only software video planes allocated by av_frame_get_buffer.
 */
void resetVideoScratchProperties(AVFrame* frame) {
    std::array<AVBufferRef*, AV_NUM_DATA_POINTERS> buffers{};
    std::array<uint8_t*, AV_NUM_DATA_POINTERS> data{};
    std::array<int, AV_NUM_DATA_POINTERS> strides{};
    for (size_t plane = 0; plane < buffers.size(); ++plane) {
        buffers[plane] = std::exchange(frame->buf[plane], nullptr);
        data[plane] = frame->data[plane];
        strides[plane] = frame->linesize[plane];
    }
    av_frame_unref(frame);
    frame->extended_data = frame->data;
    for (size_t plane = 0; plane < buffers.size(); ++plane) {
        frame->buf[plane] = buffers[plane];
        frame->data[plane] = data[plane];
        frame->linesize[plane] = strides[plane];
    }
}

/** Prepares one session-owned scratch frame, retaining compatible writable pixel storage. */
AVFrame* prepareVideoScratch(AVFrame*& slot, int format, int width, int height, const char* allocationError) {
    if (!slot) slot = av_frame_alloc();
    check(slot, "pixel_frame_allocation_refused");
    const bool reusable = slot->format == format && slot->width == width && slot->height == height &&
        av_frame_is_writable(slot) && slot->extended_data == slot->data && slot->nb_extended_buf == 0;
    if (reusable) {
        resetVideoScratchProperties(slot);
    } else {
        av_frame_unref(slot);
    }
    slot->format = format;
    slot->width = width;
    slot->height = height;
    if (!reusable) check(av_frame_get_buffer(slot, kConversionAlignment) >= 0, allocationError);
    return slot;
}

/**
 * Scale one validated frame in its source encoding, map it to packed RGBA and copy width * 4 bytes per row into out.
 * The caller has checked the frame budget, colour metadata, pixel format, alignment, geometry and out's capacity.
 */
void convertToRgba(VideoConversion& conversion, const AVFrame* frame, int width, int height, bool playbackColors,
                   int threads, uint8_t* out) {
    const AVFrame* colorSource = frame;
    if (frame->width != width || frame->height != height) {
        // Downscale in the unchanged source encoding first: CMS otherwise allocates at full source dimensions.
        auto* scaled = prepareVideoScratch(
            conversion.scaledScratch, frame->format, width, height, "pixel_scale_allocation_refused");
        check(av_frame_copy_props(scaled, frame) >= 0, "pixel_properties_allocation_refused");
        scaled->sample_aspect_ratio = {1, 1};
        scaled->crop_left = scaled->crop_right = 0;
        scaled->crop_top = scaled->crop_bottom = 0;
        check(sws_scale_frame(dynamicScaler(conversion.scale, threads), scaled, frame) >= 0, "pixel_scale_failed");
        colorSource = scaled;
    }
    // Do not copy source HDR side data onto this SDR destination.
    auto* rgba = prepareVideoScratch(
        conversion.rgbaScratch, AV_PIX_FMT_RGBA, width, height, "pixel_rgba_allocation_refused");
    rgba->sample_aspect_ratio = {1, 1};
    rgba->color_range = AVCOL_RANGE_JPEG;
    rgba->colorspace = AVCOL_SPC_RGB;
    rgba->color_primaries = AVCOL_PRI_BT709;
    rgba->color_trc = AVCOL_TRC_IEC61966_2_1;
    // Playing frames and player posters retain the transfer of explicitly tagged SDR BT.709.
    // Matrix and range conversion still produce packed RGB.
    const bool displayReferredBt709 = playbackColors && frame->format == AV_PIX_FMT_YUV420P &&
        frame->color_range == AVCOL_RANGE_MPEG && frame->colorspace == AVCOL_SPC_BT709 &&
        frame->color_primaries == AVCOL_PRI_BT709 && frame->color_trc == AVCOL_TRC_BT709 &&
        !av_frame_get_side_data(frame, AV_FRAME_DATA_ICC_PROFILE) &&
        !av_frame_get_side_data(frame, AV_FRAME_DATA_MASTERING_DISPLAY_METADATA) &&
        !av_frame_get_side_data(frame, AV_FRAME_DATA_DYNAMIC_HDR_PLUS) &&
        !av_frame_get_side_data(frame, AV_FRAME_DATA_CONTENT_LIGHT_LEVEL);
    if (displayReferredBt709) rgba->color_trc = AVCOL_TRC_BT709;
    rgba->flags = frame->flags & (AV_FRAME_FLAG_INTERLACED | AV_FRAME_FLAG_TOP_FIELD_FIRST);
    check(sws_scale_frame(dynamicScaler(conversion.colors, threads), rgba, colorSource) >= 0,
          "pixel_color_conversion_failed");
    // Copy only packed pixel bytes; SIMD/aligned AVFrame padding never crosses the shared-output boundary.
    for (int row = 0; row < height; ++row) {
        std::memcpy(out + int64_t(row) * width * 4,
                    rgba->data[0] + int64_t(row) * rgba->linesize[0], size_t(width) * 4);
    }
}

/** Validate one decoded video frame and its output buffer, then convert it to bounded packed RGBA. */
jlongArray video(JNIEnv* env, Session& s, jobject destination, AVFrame* frame) {
    check(frame->width > 0 && frame->height > 0 && frame->width <= kMaxDimension && frame->height <= kMaxDimension &&
          int64_t(frame->width) * frame->height <= kMaxPixels, "decoded_surface_budget_refused");
    validateVideoColor(s, frame);
    const auto* descriptor = av_pix_fmt_desc_get(static_cast<AVPixelFormat>(frame->format));
    check(descriptor && av_get_padded_bits_per_pixel(descriptor) <= 64 && sws_test_frame(frame, 0) &&
          sws_test_format(static_cast<AVPixelFormat>(frame->format), 1), "unsupported_video_pixel_format");
    check(av_cpu_max_align() <= kConversionAlignment, "color_alignment_refused");
    const auto display = displayGeometry(s, frame);
    const auto fitted = conversionGeometry(display, s.edge);
    const int width = fitted.width, height = fitted.height;
    const int64_t bytes = int64_t(width) * height * 4;
    auto* out = static_cast<uint8_t*>(env->GetDirectBufferAddress(destination));
    check(out && env->GetDirectBufferCapacity(destination) >= bytes && bytes <= int64_t(kMaxAllocation),
          "video_output_capacity_refused");
    convertToRgba(s.conversion, frame, width, height, s.playbackColors, s.threads, out);
    return longs(env, {1, width, height, 0, 0, timestamp(s, s.video, frame), bytes});
}

/** Reconfigure raw audio conversion only for validated sample rates, layouts and channel bounds. */
void configureResampler(Session& s) {
    auto* frame = s.audio.frame;
    check(frame->sample_rate >= 8000 && frame->sample_rate <= 96000 && frame->ch_layout.nb_channels > 0 &&
          frame->ch_layout.nb_channels <= 8 && frame->nb_samples > 0 && frame->nb_samples <= kMaxSamples,
          "decoded_audio_budget_refused");
    if (s.resample) {
        check(frame->sample_rate == s.resampleRate && frame->format == s.resampleFormat &&
              av_channel_layout_compare(&frame->ch_layout, &s.resampleInput) == 0,
              "audio_format_change_refused");
        return;
    }
    s.outputRate = frame->sample_rate;
    s.outputChannels = std::min(2, frame->ch_layout.nb_channels);
    AVChannelLayout output{};
    av_channel_layout_default(&output, s.outputChannels);
    const int configured = swr_alloc_set_opts2(&s.resample, &output, AV_SAMPLE_FMT_S16, s.outputRate,
                                              &frame->ch_layout, static_cast<AVSampleFormat>(frame->format),
                                              frame->sample_rate, 0, nullptr);
    av_channel_layout_uninit(&output);
    check(configured >= 0 && s.resample && swr_init(s.resample) >= 0, "audio_conversion_refused");
    check(av_channel_layout_copy(&s.resampleInput, &frame->ch_layout) >= 0, "audio_layout_refused");
    s.resampleRate = frame->sample_rate;
    s.resampleFormat = frame->format;
}

/** Restrict timeline padding to the selected playback policy rather than ordinary metadata analysis. */
bool playbackPaddingEnabled(const Session& s) {
    // Waveforms/transcription and audio-only playback retain their original PCM.
    return s.wantVideo && s.wantAudio && s.video.codec && s.audio.codec;
}

/** Anchor playback PCM to the selected source timeline before applying any initial silence padding. */
void initializePlaybackAudioClock(Session& s) {
    if (s.playbackAudioClock || !playbackPaddingEnabled(s)) return;
    if (s.audio.hasFrame) {
        configureResampler(s);
    } else if (!s.resample) {
        // An empty audio track can reach EOF without producing a frame. Its
        // declared format still supplies a bounded silent playback clock.
        s.outputRate = s.audio.codec->sample_rate;
        s.outputChannels = std::min(2, s.audio.codec->ch_layout.nb_channels);
    }
    check(s.outputRate >= 8000 && s.outputRate <= 96000 && s.outputChannels >= 1 && s.outputChannels <= 2,
          "playback_clock_format_refused");
    s.playbackAudioEndSample = av_rescale_rnd(s.playbackSeekTargetUs, s.outputRate, AV_TIME_BASE, AV_ROUND_UP);
    s.playbackAudioClock = true;
}

/** Advance the source audio clock by the whole frames actually produced by the converter. */
void recordPlaybackAudio(Session& s, int64_t ptsUs, int frames) {
    if (!playbackPaddingEnabled(s)) return;
    initializePlaybackAudioClock(s);
    const int64_t start = av_rescale_q(ptsUs, AV_TIME_BASE_Q, AVRational{1, s.outputRate});
    // A preroll frame can begin before seekTarget; the parent trims its prefix.
    // Such a frame must never move the synthetic clock behind the seek target.
    s.playbackAudioEndSample = std::max(s.playbackAudioEndSample, start + frames);
}

/** Emit a bounded PCM silence block toward the selected source anchor without resetting its timeline. */
jlongArray playbackPadding(JNIEnv* env, Session& s, jobject destination, int64_t targetUs) {
    if (!playbackPaddingEnabled(s)) return nullptr;
    initializePlaybackAudioClock(s);
    // End padding at or before the next real audio sample/event. Work in sample
    // units so microsecond timestamp rounding cannot insert a sample per frame.
    const int64_t target = av_rescale_rnd(targetUs, s.outputRate, AV_TIME_BASE, AV_ROUND_DOWN);
    if (target <= s.playbackAudioEndSample) return nullptr;
    const int chunkFrames = std::min(kMaxSamples, s.outputRate / 20); // At most 50 ms of queued silence.
    const int frames = static_cast<int>(std::min<int64_t>(chunkFrames, target - s.playbackAudioEndSample));
    const int bytes = frames * s.outputChannels * 2;
    auto* output = static_cast<uint8_t*>(env->GetDirectBufferAddress(destination));
    check(output && env->GetDirectBufferCapacity(destination) >= bytes, "audio_padding_capacity_refused");
    std::memset(output, 0, static_cast<size_t>(bytes));
    const int64_t pts = av_rescale_q(s.playbackAudioEndSample, AVRational{1, s.outputRate}, AV_TIME_BASE_Q);
    s.playbackAudioEndSample += frames;
    return longs(env, {2, 0, 0, s.outputRate, s.outputChannels, pts, bytes});
}

/** Convert one raw audio frame or resampler tail into a bounded whole PCM16 output block. */
jlongArray audio(JNIEnv* env, Session& s, jobject destination, bool draining) {
    if (!draining) configureResampler(s);
    if (!s.resample) return nullptr;
    const int samples = swr_get_out_samples(s.resample, draining ? 0 : s.audio.frame->nb_samples);
    check(samples >= 0 && samples <= kMaxSamples, "audio_output_budget_refused");
    const int64_t capacity = int64_t(samples) * s.outputChannels * 2;
    auto* out = static_cast<uint8_t*>(env->GetDirectBufferAddress(destination));
    check(out && env->GetDirectBufferCapacity(destination) >= capacity, "audio_output_capacity_refused");
    uint8_t* planes[] = {out};
    const uint8_t* input[8] = {};
    if (!draining) {
        const int planeCount = av_sample_fmt_is_planar(static_cast<AVSampleFormat>(s.audio.frame->format)) ?
            s.audio.frame->ch_layout.nb_channels : 1;
        for (int i = 0; i < planeCount; ++i) input[i] = s.audio.frame->extended_data[i];
    }
    const int produced = swr_convert(s.resample, planes, samples,
                                    draining ? nullptr : input,
                                    draining ? 0 : s.audio.frame->nb_samples);
    check(produced >= 0, "audio_conversion_failed");
    if (produced == 0) return nullptr;
    const int64_t pts = draining ? s.lastAudioPts : timestamp(s, s.audio, s.audio.frame);
    s.lastAudioPts = pts + av_rescale(produced, AV_TIME_BASE, s.outputRate);
    recordPlaybackAudio(s, pts, produced);
    return longs(env, {2, 0, 0, s.outputRate, s.outputChannels, pts, int64_t(produced) * s.outputChannels * 2});
}

/**
 * Drive one codec through bounded receive/send steps and dequeue a retained packet only after successful
 * acceptance.
 */
bool pump(Session& s, Track& track, int64_t deferAfterMs = INT64_MAX) {
    if (!track.codec || track.ended || track.hasFrame) return track.hasFrame;
    for (int step = 0; step < kMaxReadSteps; ++step) {
        const auto now = monotonicMs();
        if (now >= deferAfterMs) return false;
        check(now < s.deadline, "media_read_deadline");
        av_frame_unref(track.frame);
        const int result = avcodec_receive_frame(track.codec, track.frame);
        if (result >= 0) { track.hasFrame = true; return true; }
        if (result == AVERROR_EOF) { track.ended = true; return false; }
        check(result == AVERROR(EAGAIN), "media_decode_failed");
        if (!track.packets.empty()) {
            auto queued = track.packets.front();
            auto* packet = queued.packet;
            const int sent = avcodec_send_packet(track.codec, packet);
            // receive(EAGAIN) then send(EAGAIN) violates the codec API contract.
            check(sent >= 0, "media_packet_refused");
            s.queuedBytes -= queued.retainedBytes;
            --s.queuedPackets;
            track.packets.pop_front();
            av_packet_free(&packet);
            continue;
        }
        if (s.inputEnded && !track.flushed) {
            const int sent = avcodec_send_packet(track.codec, nullptr);
            check(sent >= 0 || sent == AVERROR_EOF, "media_drain_failed");
            track.flushed = true;
            if (sent == AVERROR_EOF) { track.ended = true; return false; }
            continue;
        }
        check(!track.flushed, "media_drain_stalled");
        return false;
    }
    throw Failure("media_decode_work_budget_refused");
}

/** Convert compressed lookahead into bounded native video frames, without reading the demuxer. */
void consumeQueuedVideoForAudio(Session& s, int64_t deferAfterMs) {
    auto& video = s.video;
    while (!video.packets.empty() && video.reserveFrames.size() < kMaxReserveVideoFrames &&
           monotonicMs() < deferAfterMs) {
        if (!pump(s, video, deferAfterMs)) break;
        size_t bytes = 0;
        if (!reserveFrameBytes(*video.frame, bytes) ||
            bytes > kMaxReserveVideoBytes - video.reserveFrameBytes) break;
        video.reserveFrames.push_back({nullptr, bytes});
        auto& queued = video.reserveFrames.back();
        queued.frame = av_frame_alloc();
        if (!queued.frame) {
            video.reserveFrames.pop_back();
            break;
        }
        av_frame_move_ref(queued.frame, video.frame);
        video.hasFrame = false;
        video.reserveFrameBytes += bytes;
    }
}

/** Admit a cloned packet only after the complete retained-view cost and packet-count budgets pass. */
void queuePacket(Session& s, size_t packetLimit = kMaxQueuedPackets) {
    const int result = av_read_frame(s.format, s.packet);
    if (invalidContainerRead(result)) throw MalformedContainerRead();
    check(result >= 0 || result == AVERROR_EOF, "media_container_read_failed");
    if (result == AVERROR_EOF) { s.inputEnded = true; return; }
    Track* track = nullptr;
    if (s.wantVideo && s.packet->stream_index == s.video.index) track = &s.video;
    if (s.wantAudio && s.packet->stream_index == s.audio.index) track = &s.audio;
    if (track && !track->ended) {
        size_t retainedBytes = 0;
        check(packetRetainedBytes(*s.packet, retainedBytes) &&
              s.queuedBytes <= kMaxQueuedBytes - retainedBytes && s.queuedPackets < packetLimit,
              "compressed_lookahead_budget_refused");
        auto* owned = av_packet_clone(s.packet);
        check(owned, "packet_queue_allocation_refused");
        try {
            track->packets.push_back({owned, retainedBytes});
        } catch (...) {
            av_packet_free(&owned);
            throw;
        }
        s.queuedBytes += retainedBytes;
        ++s.queuedPackets;
    }
    av_packet_unref(s.packet);
}

/**
 * Defer conversion of pre-target video while compressed lookahead, time and read steps allow it.
 * Keep one deferred frame to cover the target when the next frame is later or the decoder ends.
 */
bool skipPrerollVideo(Session& s, AVFrame* frame, int step) {
    if (timestamp(s, s.video, frame) >= s.videoSkipBeforeUs) {
        s.videoSkipBeforeUs = INT64_MIN;
        return false;
    }
    return step < kMaxReadSteps / 2 && s.queuedPackets < kMaxQueuedPackets / 2 && s.queuedBytes < kMaxQueuedBytes / 2 &&
        monotonicMs() + kPrerollReserveMs < s.deadline;
}

// Playback may hold one video while requesting the PCM needed by its bounded raw processor.
// Optional PCM reserve can hold a bounded queue of decoded video; compressed queues retain their old limits.
/** Advance the requested track while preserving its separate EOF and bounded inter-track compressed lookahead. */
jlongArray readPreferred(JNIEnv* env, Session& s, jobject videoOut, jobject audioOut, int preferred) {
    const bool reserveAudio = preferred == 3;
    if (reserveAudio) preferred = 2;
    check(preferred == 1 || preferred == 2, "preferred_track_refused");
    const bool wantVideo = videoOut != nullptr;
    const bool wantAudio = audioOut != nullptr;
    check((preferred == 1 && wantVideo) || (preferred == 2 && wantAudio && (!reserveAudio || wantVideo)),
          "preferred_track_not_selected");
    if (!s.modeChosen) {
        s.threads = workerThreads();
        if (wantVideo) openTrack(s, s.video, AVMEDIA_TYPE_VIDEO);
        if (wantAudio) openTrack(s, s.audio, AVMEDIA_TYPE_AUDIO);
        s.modeChosen = true; s.wantVideo = wantVideo; s.wantAudio = wantAudio;
    }
    check(s.wantVideo == wantVideo && s.wantAudio == wantAudio, "output_track_selection_changed");
    Track& selected = preferred == 1 ? s.video : s.audio;
    // Frame threads may need several video packets before returning a frame, with
    // hundreds of small audio packets in between. Retained bytes stay capped.
    const bool frameThreadedVideo = preferred == 1 && s.wantAudio && selected.codec &&
        (selected.codec->active_thread_type & FF_THREAD_FRAME);
    const size_t packetLimit = kMaxQueuedPackets * (frameThreadedVideo ? s.threads : 1);
    const auto reserveWorkDeadline = std::min(s.deadline, monotonicMs() + kReserveVideoWorkMs);
    for (int step = 0; step < kMaxReadSteps; ++step) {
        check(!interrupted(&s), "media_read_deadline");
        if (!selected.pendingFrame()) pump(s, selected);
        auto* frame = selected.pendingFrame();
        if (preferred == 1 && s.prerollVideo &&
            ((!frame && selected.ended) || (frame && timestamp(s, selected, frame) > s.videoSkipBeforeUs))) {
            auto result = video(env, s, videoOut, s.prerollVideo);
            av_frame_free(&s.prerollVideo);
            return result;
        }
        if (frame) {
            if (preferred == 1 && skipPrerollVideo(s, frame, step)) {
                if (!s.prerollVideo) s.prerollVideo = av_frame_alloc();
                check(s.prerollVideo != nullptr, "video_frame_allocation");
                av_frame_unref(s.prerollVideo);
                av_frame_move_ref(s.prerollVideo, frame);
                selected.consumeFrame();
                continue;
            }
            if (preferred == 1) {
                av_frame_free(&s.prerollVideo);
                auto result = video(env, s, videoOut, frame);
                selected.consumeFrame();
                return result;
            }
            auto padding = playbackPadding(env, s, audioOut, timestamp(s, selected, frame));
            if (padding) return padding;
            auto result = audio(env, s, audioOut, false);
            selected.consumeFrame();
            if (result) return result;
            continue;
        }
        if (!selected.codec || selected.ended) {
            if (preferred == 2 && !s.resampleDrained) {
                auto result = audio(env, s, audioOut, true);
                if (result) return result;
                s.resampleDrained = true;
            }
            // AudioEnd is real decoder+resampler exhaustion, never an indefinite container-duration tail.
            return longs(env, {preferred == 1 ? 3 : 4, 0, 0, 0, 0, 0, 0});
        }
        check(!s.inputEnded, "media_track_drain_stalled");
        // An unread packet can use the whole byte budget; optional PCM probes only after the queue drains.
        if (reserveAudio) {
            consumeQueuedVideoForAudio(s, reserveWorkDeadline);
            if (s.queuedPackets != 0 || monotonicMs() >= reserveWorkDeadline) {
                return longs(env, {5, 0, 0, 0, 0, 0, 0});
            }
        }
        queuePacket(s, packetLimit);
    }
    throw Failure("media_decode_work_budget_refused");
}

/** Return the next bounded audio/video result while retaining the global EOF contract for legacy any-track reads. */
jlongArray read(JNIEnv* env, Session& s, jobject videoOut, jobject audioOut, int64_t videoEndAfterUs) {
    const bool wantVideo = videoOut != nullptr;
    const bool wantAudio = audioOut != nullptr;
    check(wantVideo || wantAudio, "output_track_required");
    if (!s.modeChosen) {
        if (wantVideo) openTrack(s, s.video, AVMEDIA_TYPE_VIDEO);
        if (wantAudio) openTrack(s, s.audio, AVMEDIA_TYPE_AUDIO);
        s.modeChosen = true;
        s.wantVideo = wantVideo;
        s.wantAudio = wantAudio;
    }
    check(s.wantVideo == wantVideo && s.wantAudio == wantAudio, "output_track_selection_changed");
    for (int step = 0; step < kMaxReadSteps; ++step) {
        check(!interrupted(&s), "media_read_deadline");
        if (wantVideo && !s.video.pendingFrame()) pump(s, s.video);
        if (wantAudio) pump(s, s.audio);
        auto* videoFrame = s.video.pendingFrame();
        const bool videoDone = !wantVideo || !s.video.codec || s.video.ended;
        const bool audioDone = !wantAudio || !s.audio.codec || s.audio.ended;
        if (wantAudio && audioDone && !s.resampleDrained) {
            // Conversion can retain real samples after decoder EOF. Emit them
            // before any synthesized gap/tail can cover their sample interval.
            auto result = audio(env, s, audioOut, true);
            if (result) return result;
            s.resampleDrained = true;
        }
        const bool videoReady = videoDone || videoFrame;
        const bool audioReady = audioDone || s.audio.hasFrame;
        // Read ahead compressed packets until each active track has one decoded
        // frame. MP4 chunk order cannot cause video to block discovery of audio.
        if (videoReady && audioReady) {
            const int64_t videoPts = videoFrame ? timestamp(s, s.video, videoFrame) : INT64_MAX;
            if (videoFrame || s.audio.hasFrame) {
                const int64_t audioPts = s.audio.hasFrame ? timestamp(s, s.audio, s.audio.frame) : INT64_MAX;
                auto padding = playbackPadding(env, s, audioOut, std::min(videoPts, audioPts));
                if (padding) return padding;
            }
            const bool chooseVideo = videoFrame &&
                (!s.audio.hasFrame || videoPts <= timestamp(s, s.audio, s.audio.frame));
            if (chooseVideo) {
                // A paused probe already has the covering pixels in videoOut.
                if (!wantAudio && videoPts > videoEndAfterUs) return longs(env, {0, 0, 0, 0, 0, 0, 0});
                auto result = video(env, s, videoOut, videoFrame);
                s.video.consumeFrame();
                return result;
            }
            if (s.audio.hasFrame) {
                auto result = audio(env, s, audioOut, false);
                s.audio.hasFrame = false;
                av_frame_unref(s.audio.frame);
                if (result) return result;
                continue;
            }
            // The last frame's display interval can extend beyond its PTS.
            // A known finite container duration keeps an audio-master parent
            // clock moving through that tail before the final EOF event.
            const int64_t duration = s.format->duration == AV_NOPTS_VALUE ? 0 :
                std::clamp<int64_t>(s.format->duration, 0, 86400000000LL);
            auto padding = playbackPadding(env, s, audioOut, duration);
            if (padding) return padding;
            return longs(env, {0, 0, 0, 0, 0, 0, 0});
        }
        check(!s.inputEnded, "media_track_drain_stalled");
        queuePacket(s);
    }
    throw Failure("media_packet_work_budget_refused");
}
} // namespace

/**
 * Admit the selected descriptor range and publish an opaque session handle only after bounded demuxer
 * initialization.
 */
extern "C" JNIEXPORT jlong JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeOpen(
    JNIEnv* env, jobject, jint fd, jlong offset, jlong length, jint edge, jboolean playbackColors) {
    std::lock_guard<std::mutex> guard(sessionMutex);
    try {
        check(sandboxInstalled.load(std::memory_order_acquire), "media_process_restriction_missing");
        check(!active, "media_session_busy");
        check(fd >= 0 && offset >= 0 && length > 0 && length <= kMaxSourceBytes && edge >= 1 && edge <= 4096,
              "selected_media_bounds_refused");
        struct stat metadata{};
        check(fstat(fd, &metadata) == 0 && S_ISREG(metadata.st_mode) && offset <= metadata.st_size &&
              length <= metadata.st_size - offset, "selected_media_range_refused");
        const int flags = fcntl(fd, F_GETFL);
        check(flags >= 0 && (flags & O_ACCMODE) == O_RDONLY, "selected_media_not_readonly");
        auto s = std::make_unique<Session>();
        s->fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
        check(s->fd >= 0, "selected_media_dup_failed");
        s->offset = offset; s->length = length; s->edge = edge;
        s->playbackColors = playbackColors == JNI_TRUE;
        s->deadline = monotonicMs() + kCallMs;
        av_max_alloc(kMaxAllocation);
        av_log_set_level(AV_LOG_QUIET);
        s->format = avformat_alloc_context();
        check(s->format, "format_allocation_refused");
        auto* buffer = static_cast<uint8_t*>(av_malloc(kIoBytes));
        check(buffer, "input_buffer_allocation_refused");
        s->io = avio_alloc_context(buffer, kIoBytes, 0, s.get(), readSelected, nullptr, seekSelected);
        if (!s->io) av_free(buffer);
        check(s->io, "input_context_allocation_refused");
        s->format->pb = s->io;
        s->format->flags |= AVFMT_FLAG_CUSTOM_IO;
        s->format->io_open = refuseSecondary;
        s->format->interrupt_callback = {interrupted, s.get()};
        s->format->probesize = 2 * 1024 * 1024;
        s->format->max_analyze_duration = 2 * AV_TIME_BASE;
        s->format->max_streams = 16;
        s->format->max_index_size = 1024 * 1024;
        s->format->max_probe_packets = 64;
        AVDictionary* options = nullptr;
        av_dict_set(&options, "format_whitelist", "mov,matroska,webm,ogg,wav,mp3,aac,flac,amr", 0);
        av_dict_set(&options, "protocol_whitelist", "", 0);
        // Stream discovery may otherwise open decoders before our surface/sample budgets.
        // An empty non-null whitelist denies every probe decoder, including late-created streams.
        av_dict_set(&options, "codec_whitelist", "", 0);
        // A failed probe cannot distinguish corruption from an unsupported container.
        // Keep that refusal generic; only a recognized demuxer may attribute invalid data.
        const AVInputFormat* detected = nullptr;
        const int probed = av_probe_input_buffer2(s->io, &detected, "", nullptr, 0, 2 * 1024 * 1024);
        const int opened = avformat_open_input(&s->format, nullptr, detected, &options);
        av_dict_free(&options);
        // Only explicit demuxer invalid-data refusals classify the selected container as corrupt.
        // Unsupported codecs, budgets, allocation, interrupted work and IO remain generic.
        if (probed >= 0 && detected && opened == AVERROR_INVALIDDATA) return -1;
        check(opened >= 0, "media_container_refused");
        // Stream discovery can fail on valid unsupported codec parameters; keep it generic.
        check(avformat_find_stream_info(s->format, nullptr) >= 0, "media_stream_info_refused");
        selectTrack(*s, s->video, AVMEDIA_TYPE_VIDEO);
        selectTrack(*s, s->audio, AVMEDIA_TYPE_AUDIO);
        check(s->video.index >= 0 || s->audio.index >= 0, "no_media_track");
        s->packet = av_packet_alloc();
        check(s->packet, "media_packet_allocation_refused");
        check(nextHandle <= uint64_t(std::numeric_limits<int64_t>::max()), "media_generation_exhausted");
        activeHandle = static_cast<int64_t>(nextHandle++);
        active = std::move(s);
        return activeHandle;
    } catch (const std::exception& error) { fail(env, error.what()); return 0; }
}

/** Retire only the session matching this handle; a stale close cannot destroy its replacement. */
extern "C" JNIEXPORT void JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeClose(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> guard(sessionMutex);
    if (active && activeHandle == handle) { active.reset(); activeHandle = 0; }
}

/** Return validated scalar stream metadata from the current session without exposing native object ownership. */
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeInfo(JNIEnv* env, jobject, jlong handle) {
    std::lock_guard<std::mutex> guard(sessionMutex);
    try {
        auto& s = session(handle);
        int width = 0, height = 0, rotation = 0, rate = 0, channels = 0;
        if (s.video.index >= 0) {
            auto* stream = s.format->streams[s.video.index];
            width = stream->codecpar->width; height = stream->codecpar->height;
            if (width > 0 && height > 0) {
                const auto display = displayGeometry(s, nullptr);
                width = display.width; height = display.height;
            }
            const auto* matrix = av_packet_side_data_get(stream->codecpar->coded_side_data,
                                                         stream->codecpar->nb_coded_side_data,
                                                         AV_PKT_DATA_DISPLAYMATRIX);
            if (matrix && matrix->size >= 9 * sizeof(int32_t)) {
                const double value = -av_display_rotation_get(reinterpret_cast<const int32_t*>(matrix->data));
                if (std::isfinite(value)) rotation = (int(std::lround(value)) % 360 + 360) % 360;
            }
        }
        if (s.audio.index >= 0) {
            auto* parameters = s.format->streams[s.audio.index]->codecpar;
            rate = parameters->sample_rate; channels = std::min(2, parameters->ch_layout.nb_channels);
        }
        const auto duration = s.format->duration == AV_NOPTS_VALUE ? 0 :
            std::clamp<int64_t>(s.format->duration, 0, 86400000000LL);
        return longs(env, {width, height, duration, rotation, rate, channels});
    } catch (const std::exception& error) { fail(env, error.what()); return nullptr; }
}

/** Serialize one any-track read and translate worker failures before returning a JNI payload. */
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeRead(
    JNIEnv* env, jobject, jlong handle, jobject videoOut, jobject audioOut, jlong videoEndAfterUs) {
    std::lock_guard<std::mutex> guard(sessionMutex);
    try { return read(env, session(handle), videoOut, audioOut, videoEndAfterUs); }
    catch (const MalformedContainerRead&) { return longs(env, {-1}); }
    catch (const std::exception& error) { fail(env, error.what()); return nullptr; }
}

/** Serialize one explicitly selected-track read with the same bounded native failure boundary. */
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeReadPreferred(
    JNIEnv* env, jobject, jlong handle, jobject videoOut, jobject audioOut, jint preferred) {
    std::lock_guard<std::mutex> guard(sessionMutex);
    try { return readPreferred(env, session(handle), videoOut, audioOut, preferred); }
    catch (const MalformedContainerRead&) { return longs(env, {-1}); }
    catch (const std::exception& error) { fail(env, error.what()); return nullptr; }
}

/**
 * Flush retained packets and decoder state before moving the current session to the bounded requested source
 * time.
 */
extern "C" JNIEXPORT void JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeSeek(
    JNIEnv* env, jobject, jlong handle, jlong timeUs) {
    std::lock_guard<std::mutex> guard(sessionMutex);
    try {
        auto& s = session(handle);
        check(timeUs >= 0 && timeUs <= 86400000000LL, "seek_range_refused");
        const int64_t origin = s.format->start_time == AV_NOPTS_VALUE ? 0 : s.format->start_time;
        check(!((origin > 0 && timeUs > INT64_MAX - origin) || (origin < 0 && timeUs < INT64_MIN - origin)),
              "seek_timestamp_overflow");
        const int64_t target = timeUs + origin;
        check(avformat_seek_file(s.format, -1, INT64_MIN, target, target, 0) >= 0, "media_seek_refused");
        for (auto* track : {&s.video, &s.audio}) {
            if (track->codec) avcodec_flush_buffers(track->codec);
            track->flushed = false; track->ended = false; track->hasFrame = false;
            track->clearReservedFrames();
            if (track->frame) av_frame_unref(track->frame);
            for (auto& queued : track->packets) av_packet_free(&queued.packet);
            track->packets.clear();
        }
        av_packet_unref(s.packet);
        s.queuedBytes = 0; s.queuedPackets = 0;
        s.inputEnded = false; s.resampleDrained = false;
        swr_free(&s.resample); av_channel_layout_uninit(&s.resampleInput);
        s.resampleRate = 0; s.resampleFormat = -1; s.lastAudioPts = timeUs;
        s.playbackAudioClock = false; s.playbackSeekTargetUs = timeUs; s.playbackAudioEndSample = 0;
        av_frame_free(&s.prerollVideo);
        s.videoSkipBeforeUs = timeUs;
    } catch (const std::exception& error) { fail(env, error.what()); }
}

// Bounded diagnostics only: null exec/clone3 arguments cannot create a process even without this filter.
// Layout v1: [version, installed, callerNNP, callerMode, execErrno,
//             pthreadCreateResult, threadNNP, threadMode, threadExecErrno].
/** Return bounded observations from existing and newly created threads without claiming device qualification. */
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeSandboxDiagnostics(JNIEnv* env, jobject) {
    try {
        check(sandboxInstalled.load(std::memory_order_acquire), "media_process_restriction_missing");
        check(reserveDiagnosticCall(), "media_diagnostic_budget_refused");
        SandboxThreadStatus caller;
        collectSandboxThreadStatus(&caller);
        SandboxThreadStatus child;
        pthread_t thread{};
        const int created = pthread_create(&thread, nullptr, collectSandboxThreadStatus, &child);
        // A join failure cannot let a thread retain a pointer into this JNI stack.
        if (created == 0 && pthread_join(thread, nullptr) != 0) _exit(125);
        return longs(env, {1, 1, caller.noNewPrivileges, caller.mode, caller.execErrno,
                           created, child.noNewPrivileges, child.mode, child.execErrno});
    } catch (const std::exception& error) { fail(env, error.what()); return nullptr; }
}

// Only a dedicated disposable diagnostic worker calls this: an existing Android filter may SIGSYS clone3.
/** Probe clone3 denial within the diagnostic budget; unsupported or fatal platform behavior remains observable. */
extern "C" JNIEXPORT jint JNICALL
Java_dev_ipf_whitenoise_android_media_sandbox_NativeMediaEngine_nativeSandboxClone3Errno(JNIEnv* env, jobject) {
    try {
        check(sandboxInstalled.load(std::memory_order_acquire), "media_process_restriction_missing");
        check(reserveDiagnosticCall(), "media_diagnostic_budget_refused");
        errno = 0;
        const long result = syscall(__NR_clone3, nullptr, 0);
        return result == -1 ? errno : 0;
    } catch (const std::exception& error) { fail(env, error.what()); return -1; }
}
