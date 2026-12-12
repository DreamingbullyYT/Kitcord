#include <jni.h>
#include <pipewire/pipewire.h>
#include <spa/param/video/format-utils.h>
#include <spa/param/video/type-info.h>
#include <spa/utils/result.h>
#include <gio/gio.h>
#include <gio/gunixfdlist.h>
#include <x264.h>
#include <linux/videodev2.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/poll.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include <errno.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <memory>
#include <map>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
constexpr int MAX_WIDTH = 1920;
constexpr int MAX_HEIGHT = 1080;
constexpr size_t MAX_RAW_BYTES = 16u * 1024u * 1024u;
constexpr size_t MAX_ENCODED_FRAMES = 3;

void require(bool condition, const std::string& message) {
    if (!condition) throw std::runtime_error(message);
}

int64_t monotonic90k() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now().time_since_epoch()).count() * 90 / 1'000'000;
}

enum class PixelFormat { BGRX, BGRA, RGBX, RGBA, YUYV, RGB24, BGR24, NV12 };

struct RawFrame {
    int width = 0;
    int height = 0;
    int stride = 0;
    PixelFormat format = PixelFormat::BGRX;
    int64_t pts = 0;
    std::vector<uint8_t> bytes;
};

struct EncodedFrame {
    int32_t timestamp = 0;
    std::vector<uint8_t> bytes;
};

class H264Encoder {
public:
    explicit H264Encoder(int bitrateKbps) : bitrateKbps_(bitrateKbps) {}
    ~H264Encoder() { close(); }

    void close() {
        if (pictureAllocated_) {
            x264_picture_clean(&picture_);
            pictureAllocated_ = false;
        }
        if (encoder_) {
            x264_encoder_close(encoder_);
            encoder_ = nullptr;
        }
        width_ = height_ = 0;
    }

    std::vector<uint8_t> encode(const RawFrame& frame, bool forceIdr) {
        require(frame.width >= 2 && frame.height >= 2 &&
                frame.width <= MAX_WIDTH && frame.height <= MAX_HEIGHT &&
                (frame.width & 1) == 0 && (frame.height & 1) == 0,
                "Capture returned an unsupported video size.");
        require(!frame.bytes.empty() && frame.bytes.size() <= MAX_RAW_BYTES,
                "Capture returned an invalid video buffer.");

        if (!encoder_ || frame.width != width_ || frame.height != height_) {
            close();
            open(frame.width, frame.height);
        }

        convertToI420(frame);
        picture_.i_pts = frame.pts;
        picture_.i_type = forceIdr ? X264_TYPE_IDR : X264_TYPE_AUTO;

        x264_nal_t* nals = nullptr;
        int nalCount = 0;
        x264_picture_t output;
        x264_picture_init(&output);
        const int result = x264_encoder_encode(encoder_, &nals, &nalCount, &picture_, &output);
        require(result >= 0, "H.264 encoding failed.");

        std::vector<uint8_t> encoded;
        for (int i = 0; i < nalCount; ++i) {
            if (nals[i].i_payload <= 0) continue;
            encoded.insert(encoded.end(), nals[i].p_payload,
                           nals[i].p_payload + nals[i].i_payload);
        }
        return encoded;
    }

private:
    void open(int width, int height) {
        x264_param_t param;
        require(x264_param_default_preset(&param, "ultrafast", "zerolatency") == 0,
                "Could not configure the H.264 encoder.");
        param.i_width = width;
        param.i_height = height;
        param.i_csp = X264_CSP_I420;
        param.i_fps_num = 30;
        param.i_fps_den = 1;
        param.i_timebase_num = 1;
        param.i_timebase_den = 90000;
        param.b_vfr_input = 1;
        param.i_keyint_max = 60;
        param.i_keyint_min = 1;
        param.i_bframe = 0;
        param.b_repeat_headers = 1;
        param.b_annexb = 1;
        param.i_log_level = X264_LOG_NONE;
        param.rc.i_rc_method = X264_RC_ABR;
        param.rc.i_bitrate = bitrateKbps_;
        param.rc.i_vbv_max_bitrate = bitrateKbps_;
        param.rc.i_vbv_buffer_size = bitrateKbps_ * 2;
        param.rc.f_rate_tolerance = 1.0f;
        require(x264_param_apply_profile(&param, "baseline") == 0,
                "Could not select the H.264 baseline profile.");

        encoder_ = x264_encoder_open(&param);
        require(encoder_ != nullptr, "Could not open the H.264 encoder.");
        if (x264_picture_alloc(&picture_, X264_CSP_I420, width, height) < 0) {
            close();
            throw std::runtime_error("Could not allocate H.264 frame buffers.");
        }
        pictureAllocated_ = true;
        width_ = width;
        height_ = height;
    }

    static uint8_t clampByte(int value) {
        return static_cast<uint8_t>(std::clamp(value, 0, 255));
    }

    static void rgbToYuv(uint8_t r, uint8_t g, uint8_t b,
                         uint8_t& y, uint8_t& u, uint8_t& v) {
        // BT.709 limited-range conversion.
        y = clampByte(16 + ((47 * r + 157 * g + 16 * b + 128) >> 8));
        u = clampByte(128 + ((-26 * r - 87 * g + 112 * b + 128) >> 8));
        v = clampByte(128 + ((112 * r - 102 * g - 10 * b + 128) >> 8));
    }

    void convertToI420(const RawFrame& frame) {
        const int w = frame.width;
        const int h = frame.height;
        uint8_t* yPlane = picture_.img.plane[0];
        uint8_t* uPlane = picture_.img.plane[1];
        uint8_t* vPlane = picture_.img.plane[2];
        const int yStride = picture_.img.i_stride[0];
        const int uvStride = picture_.img.i_stride[1];

        if (frame.format == PixelFormat::NV12) {
            const size_t yBytes = static_cast<size_t>(frame.stride) * h;
            require(frame.stride >= w && frame.bytes.size() >= yBytes + static_cast<size_t>(frame.stride) * (h / 2),
                    "Camera returned an incomplete NV12 frame.");
            for (int row = 0; row < h; ++row)
                std::memcpy(yPlane + row * yStride, frame.bytes.data() + static_cast<size_t>(row) * frame.stride, w);
            const uint8_t* uv = frame.bytes.data() + yBytes;
            for (int row = 0; row < h / 2; ++row) {
                for (int col = 0; col < w / 2; ++col) {
                    uPlane[row * uvStride + col] = uv[static_cast<size_t>(row) * frame.stride + col * 2];
                    vPlane[row * uvStride + col] = uv[static_cast<size_t>(row) * frame.stride + col * 2 + 1];
                }
            }
            return;
        }

        if (frame.format == PixelFormat::YUYV) {
            require(frame.stride >= w * 2 &&
                    frame.bytes.size() >= static_cast<size_t>(frame.stride) * h,
                    "Camera returned an incomplete YUYV frame.");
            for (int row = 0; row < h; ++row) {
                const uint8_t* src = frame.bytes.data() + static_cast<size_t>(row) * frame.stride;
                for (int col = 0; col < w; col += 2) {
                    yPlane[row * yStride + col] = src[col * 2];
                    yPlane[row * yStride + col + 1] = src[col * 2 + 2];
                }
            }
            for (int row = 0; row < h; row += 2) {
                const uint8_t* top = frame.bytes.data() + static_cast<size_t>(row) * frame.stride;
                const uint8_t* bottom = frame.bytes.data() + static_cast<size_t>(row + 1) * frame.stride;
                for (int col = 0; col < w; col += 2) {
                    const int index = col * 2;
                    uPlane[(row / 2) * uvStride + col / 2] =
                        static_cast<uint8_t>((static_cast<int>(top[index + 1]) + bottom[index + 1] + 1) / 2);
                    vPlane[(row / 2) * uvStride + col / 2] =
                        static_cast<uint8_t>((static_cast<int>(top[index + 3]) + bottom[index + 3] + 1) / 2);
                }
            }
            return;
        }

        const int channels = (frame.format == PixelFormat::RGB24 || frame.format == PixelFormat::BGR24) ? 3 : 4;
        require(frame.stride >= w * channels &&
                frame.bytes.size() >= static_cast<size_t>(frame.stride) * h,
                "Capture returned an incomplete RGB frame.");
        for (int row = 0; row < h; row += 2) {
            const uint8_t* top = frame.bytes.data() + static_cast<size_t>(row) * frame.stride;
            const uint8_t* bottom = frame.bytes.data() + static_cast<size_t>(row + 1) * frame.stride;
            for (int col = 0; col < w; ++col) {
                auto convertPixel = [&](const uint8_t* pixel, uint8_t& y, uint8_t& u, uint8_t& v) {
                    const bool bgr = frame.format == PixelFormat::BGRX ||
                        frame.format == PixelFormat::BGRA || frame.format == PixelFormat::BGR24;
                    const uint8_t r = pixel[bgr ? 2 : 0];
                    const uint8_t g = pixel[1];
                    const uint8_t b = pixel[bgr ? 0 : 2];
                    rgbToYuv(r, g, b, y, u, v);
                };
                uint8_t yy, uu, vv;
                convertPixel(top + col * channels, yy, uu, vv);
                yPlane[row * yStride + col] = yy;
                convertPixel(bottom + col * channels, yy, uu, vv);
                yPlane[(row + 1) * yStride + col] = yy;
            }
            for (int col = 0; col < w; col += 2) {
                uint8_t y0, u0, v0, y1, u1, v1, y2, u2, v2, y3, u3, v3;
                auto convertPixel = [&](const uint8_t* pixel, uint8_t& y, uint8_t& u, uint8_t& v) {
                    const bool bgr = frame.format == PixelFormat::BGRX ||
                        frame.format == PixelFormat::BGRA || frame.format == PixelFormat::BGR24;
                    rgbToYuv(pixel[bgr ? 2 : 0], pixel[1], pixel[bgr ? 0 : 2], y, u, v);
                };
                convertPixel(top + col * channels, y0, u0, v0);
                convertPixel(top + (col + 1) * channels, y1, u1, v1);
                convertPixel(bottom + col * channels, y2, u2, v2);
                convertPixel(bottom + (col + 1) * channels, y3, u3, v3);
                uPlane[(row / 2) * uvStride + col / 2] =
                    static_cast<uint8_t>((u0 + u1 + u2 + u3 + 2) / 4);
                vPlane[(row / 2) * uvStride + col / 2] =
                    static_cast<uint8_t>((v0 + v1 + v2 + v3 + 2) / 4);
            }
        }
    }

    int bitrateKbps_;
    int width_ = 0;
    int height_ = 0;
    x264_t* encoder_ = nullptr;
    x264_picture_t picture_{};
    bool pictureAllocated_ = false;
};

class Capture {
public:
    explicit Capture(bool screen) : screen_(screen), encoder_(screen ? 3500 : 2500) {}
    virtual ~Capture() { stop(); }

    void startWorker() {
        worker_ = std::thread([this] { encodeLoop(); });
    }

    void stop() {
        if (stopped_.exchange(true)) return;
        sourceStop_.store(true);
        stopSource();
        queueCv_.notify_all();
        if (sourceThread_.joinable()) sourceThread_.join();
        if (worker_.joinable()) worker_.join();
        std::lock_guard<std::mutex> guard(queueMutex_);
        rawFrames_.clear();
        encodedFrames_.clear();
    }

    void requestKeyframe() { requestIdr_.store(true); }

    bool poll(EncodedFrame& result) {
        std::lock_guard<std::mutex> guard(outputMutex_);
        if (encodedFrames_.empty()) return false;
        result = std::move(encodedFrames_.front());
        encodedFrames_.pop_front();
        return true;
    }

    void push(RawFrame&& frame) {
        if (stopped_.load() || frame.bytes.empty() || frame.bytes.size() > MAX_RAW_BYTES) return;
        {
            std::lock_guard<std::mutex> guard(queueMutex_);
            if (rawFrames_.size() >= 2) {
                rawFrames_.pop_front();
                requestIdr_.store(true);
            }
            rawFrames_.push_back(std::move(frame));
        }
        queueCv_.notify_one();
    }

    bool screen() const { return screen_; }
    std::atomic<bool> sourceStop_{false};
    std::thread sourceThread_;

    void setSourceStop() { sourceStop_.store(true); }

private:
    void encodeLoop() {
        while (!stopped_.load()) {
            RawFrame frame;
            {
                std::unique_lock<std::mutex> lock(queueMutex_);
                queueCv_.wait_for(lock, std::chrono::milliseconds(100), [&] {
                    return stopped_.load() || !rawFrames_.empty();
                });
                if (stopped_.load()) break;
                if (rawFrames_.empty()) continue;
                frame = std::move(rawFrames_.front());
                rawFrames_.pop_front();
            }
            try {
                auto bytes = encoder_.encode(frame, requestIdr_.exchange(false));
                if (bytes.empty()) continue;
                EncodedFrame encoded;
                encoded.timestamp = static_cast<int32_t>(frame.pts);
                encoded.bytes = std::move(bytes);
                std::lock_guard<std::mutex> guard(outputMutex_);
                if (encodedFrames_.size() >= MAX_ENCODED_FRAMES) {
                    encodedFrames_.pop_front();
                    requestIdr_.store(true);
                }
                encodedFrames_.push_back(std::move(encoded));
            } catch (...) {
                // Capture may renegotiate its dimensions. The next valid frame can re-open x264.
                encoder_.close();
            }
        }
    }

    virtual void stopSource() {}

    const bool screen_;
    std::atomic<bool> stopped_{false};
    std::atomic<bool> requestIdr_{true};
    std::mutex queueMutex_;
    std::condition_variable queueCv_;
    std::deque<RawFrame> rawFrames_;
    std::mutex outputMutex_;
    std::deque<EncodedFrame> encodedFrames_;
    H264Encoder encoder_;
    std::thread worker_;
};

struct PortalResponse {
    std::string requestPath;
    bool complete = false;
    guint code = 2;
    GVariant* results = nullptr;
};

void onPortalResponse(GDBusConnection*, const gchar*, const gchar* objectPath,
                      const gchar*, const gchar*, GVariant* parameters, gpointer userData) {
    auto* response = static_cast<PortalResponse*>(userData);
    if (!response->requestPath.empty() && response->requestPath != objectPath) return;
    if (response->complete) return;
    GVariant* results = nullptr;
    g_variant_get(parameters, "(u@a{sv})", &response->code, &results);
    response->results = results;
    response->complete = true;
}

GVariant* makeOptions(const std::vector<std::pair<const char*, GVariant*>>& values) {
    GVariantBuilder builder;
    g_variant_builder_init(&builder, G_VARIANT_TYPE_VARDICT);
    for (const auto& entry : values) g_variant_builder_add(&builder, "{sv}", entry.first, entry.second);
    return g_variant_builder_end(&builder);
}

GVariant* portalRequest(GDBusConnection* bus, const char* method, GVariant* parameters) {
    PortalResponse response;
    const guint subscription = g_dbus_connection_signal_subscribe(
        bus, "org.freedesktop.portal.Desktop", "org.freedesktop.portal.Request",
        "Response", nullptr, nullptr, G_DBUS_SIGNAL_FLAGS_NONE, onPortalResponse, &response, nullptr);

    GError* error = nullptr;
    GVariant* reply = g_dbus_connection_call_sync(
        bus, "org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
        "org.freedesktop.portal.ScreenCast", method, parameters, G_VARIANT_TYPE("(o)"),
        G_DBUS_CALL_FLAGS_NONE, 30000, nullptr, &error);
    if (!reply) {
        g_dbus_connection_signal_unsubscribe(bus, subscription);
        std::string message = error ? error->message : "Portal request failed.";
        if (error) g_error_free(error);
        throw std::runtime_error(message);
    }

    const gchar* path = nullptr;
    g_variant_get(reply, "(&o)", &path);
    response.requestPath = path ? path : "";
    g_variant_unref(reply);

    const auto deadline = Clock::now() + std::chrono::seconds(90);
    while (!response.complete && Clock::now() < deadline) {
        while (g_main_context_iteration(nullptr, FALSE)) {}
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    g_dbus_connection_signal_unsubscribe(bus, subscription);
    require(response.complete, "Screen capture permission dialog timed out.");
    require(response.code == 0, response.code == 1
        ? "Screen capture was cancelled." : "The screen capture portal rejected the request.");
    return response.results;
}

class PipeWireScreenCapture : public Capture {
public:
    PipeWireScreenCapture() : Capture(true) {}
    ~PipeWireScreenCapture() override { stop(); }

    void start() {
        pw_init(nullptr, nullptr);
        pwThreadLoop_ = pw_thread_loop_new("kitcord-screen-capture", nullptr);
        require(pwThreadLoop_ != nullptr, "Could not create the PipeWire thread loop.");
        context_ = pw_context_new(pw_thread_loop_get_loop(pwThreadLoop_), nullptr, 0);
        require(context_ != nullptr, "Could not create the PipeWire context.");

        uint32_t nodeId = 0;
        uint64_t serial = 0;
        int remoteFd = openPortal(&nodeId, &serial);
        require(remoteFd >= 0, "The screen capture portal did not provide a PipeWire connection.");

        // pw_context_connect_fd takes ownership of the socket and closes it on disconnect.
        core_ = pw_context_connect_fd(context_, remoteFd, nullptr, 0);
        require(core_ != nullptr, "Could not connect to the portal PipeWire remote.");

        std::string target = serial ? std::to_string(serial) : std::to_string(nodeId);
        auto* properties = pw_properties_new(
            PW_KEY_MEDIA_TYPE, "Video",
            PW_KEY_MEDIA_CATEGORY, "Capture",
            PW_KEY_MEDIA_ROLE, "Screen",
            PW_KEY_TARGET_OBJECT, target.c_str(),
            nullptr);
        stream_ = pw_stream_new(core_, "Kitcord Screen Capture", properties);
        require(stream_ != nullptr, "Could not create the PipeWire capture stream.");

        // PipeWire stores this callback table in its listener; it must outlive start().
        static const pw_stream_events events = [] {
            pw_stream_events value{};
            value.version = PW_VERSION_STREAM_EVENTS;
            value.state_changed = onStateChanged;
            value.param_changed = onParamChanged;
            value.process = onProcess;
            return value;
        }();
        pw_stream_add_listener(stream_, &streamListener_, &events, this);

        require(pw_thread_loop_start(pwThreadLoop_) == 0, "Could not start the PipeWire event loop.");
        loopStarted_ = true;
        pw_thread_loop_lock(pwThreadLoop_);
        uint8_t podBuffer[1024];
        spa_pod_builder builder = SPA_POD_BUILDER_INIT(podBuffer, sizeof(podBuffer));
        spa_rectangle defaultSize = SPA_RECTANGLE(1280, 720);
        spa_rectangle minSize = SPA_RECTANGLE(320, 180);
        spa_rectangle maxSize = SPA_RECTANGLE(MAX_WIDTH, MAX_HEIGHT);
        spa_fraction defaultRate = SPA_FRACTION(30, 1);
        spa_fraction minRate = SPA_FRACTION(1, 1);
        spa_fraction maxRate = SPA_FRACTION(60, 1);
        const spa_pod* params[1];
        params[0] = static_cast<const spa_pod*>(spa_pod_builder_add_object(
            &builder, SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat,
            SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
            SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw),
            SPA_FORMAT_VIDEO_format, SPA_POD_CHOICE_ENUM_Id(4,
                SPA_VIDEO_FORMAT_BGRx, SPA_VIDEO_FORMAT_BGRA,
                SPA_VIDEO_FORMAT_RGBx, SPA_VIDEO_FORMAT_RGBA),
            SPA_FORMAT_VIDEO_size, SPA_POD_CHOICE_RANGE_Rectangle(&defaultSize, &minSize, &maxSize),
            SPA_FORMAT_VIDEO_framerate, SPA_POD_CHOICE_RANGE_Fraction(&defaultRate, &minRate, &maxRate)));
        const int result = pw_stream_connect(stream_, PW_DIRECTION_INPUT, PW_ID_ANY,
            static_cast<pw_stream_flags>(PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS),
            params, 1);
        pw_thread_loop_unlock(pwThreadLoop_);
        require(result >= 0, "Could not connect to the PipeWire screen stream.");

        const auto deadline = Clock::now() + std::chrono::seconds(10);
        while (!formatReady_.load() && !sourceFailed_.load() && Clock::now() < deadline)
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        require(formatReady_.load(), sourceError_.empty()
            ? "Timed out waiting for the PipeWire video format." : sourceError_);
        startWorker();
    }

protected:
    void stopSource() override { closePipeWire(); }

private:
    int openPortal(uint32_t* nodeId, uint64_t* serial) {
        GError* error = nullptr;
        GDBusConnection* bus = g_bus_get_sync(G_BUS_TYPE_SESSION, nullptr, &error);
        if (!bus) {
            std::string message = error ? error->message : "Could not connect to the desktop portal.";
            if (error) g_error_free(error);
            throw std::runtime_error(message);
        }
        bus_ = bus;

        const std::string token = "kitcord" + std::to_string(monotonic90k());
        GVariant* createOptions = makeOptions({
            {"handle_token", g_variant_new_string((token + "c").c_str())},
            {"session_handle_token", g_variant_new_string((token + "s").c_str())}
        });
        GVariant* created = portalRequest(bus_, "CreateSession", g_variant_new("(@a{sv})", createOptions));
        const gchar* session = nullptr;
        require(g_variant_lookup(created, "session_handle", "&s", &session),
                "The screen capture portal did not create a session.");
        sessionPath_ = session;
        g_variant_unref(created);

        GVariant* selectOptions = makeOptions({
            {"handle_token", g_variant_new_string((token + "l").c_str())},
            {"types", g_variant_new_uint32(3)},
            {"multiple", g_variant_new_boolean(FALSE)},
            {"cursor_mode", g_variant_new_uint32(2)}
        });
        GVariant* selected = portalRequest(bus_, "SelectSources",
            g_variant_new("(o@a{sv})", sessionPath_.c_str(), selectOptions));
        if (selected) g_variant_unref(selected);

        GVariant* startOptions = makeOptions({
            {"handle_token", g_variant_new_string((token + "t").c_str())}
        });
        GVariant* started = portalRequest(bus_, "Start",
            g_variant_new("(os@a{sv})", sessionPath_.c_str(), "", startOptions));
        GVariant* streams = g_variant_lookup_value(started, "streams", G_VARIANT_TYPE("a(ua{sv})"));
        require(streams != nullptr, "The screen capture portal returned no PipeWire streams.");
        GVariantIter iterator;
        g_variant_iter_init(&iterator, streams);
        GVariant* properties = nullptr;
        gboolean found = FALSE;
        while (g_variant_iter_next(&iterator, "(u@a{sv})", nodeId, &properties)) {
            found = TRUE;
            g_variant_lookup(properties, "pipewire-serial", "t", serial);
            g_variant_unref(properties);
            break;
        }
        g_variant_unref(streams);
        g_variant_unref(started);
        require(found, "The screen capture portal returned an empty stream list.");

        GUnixFDList* fdList = nullptr;
        GVariant* fdReply = g_dbus_connection_call_with_unix_fd_list_sync(
            bus_, "org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
            "org.freedesktop.portal.ScreenCast", "OpenPipeWireRemote",
            g_variant_new("(o@a{sv})", sessionPath_.c_str(), makeOptions({})),
            G_VARIANT_TYPE("(h)"), G_DBUS_CALL_FLAGS_NONE, 30000,
            nullptr, &fdList, nullptr, &error);
        if (!fdReply) {
            std::string message = error ? error->message : "Could not open the PipeWire screen-capture connection.";
            if (error) g_error_free(error);
            throw std::runtime_error(message);
        }
        gint32 handle = -1;
        g_variant_get(fdReply, "(h)", &handle);
        const int fd = g_unix_fd_list_get(fdList, handle, &error);
        g_variant_unref(fdReply);
        if (fdList) g_object_unref(fdList);
        require(fd >= 0, error ? error->message : "Invalid PipeWire file descriptor.");
        return fd;
    }

    static void onStateChanged(void* data, pw_stream_state, pw_stream_state state, const char* error) {
        auto* self = static_cast<PipeWireScreenCapture*>(data);
        if (state == PW_STREAM_STATE_ERROR) {
            self->sourceError_ = error ? error : "PipeWire screen capture stopped.";
            self->sourceFailed_.store(true);
        }
    }

    static void onParamChanged(void* data, uint32_t id, const spa_pod* param) {
        auto* self = static_cast<PipeWireScreenCapture*>(data);
        if (!param || id != SPA_PARAM_Format) return;
        spa_video_info_raw info{};
        if (spa_format_video_raw_parse(param, &info) < 0) return;
        PixelFormat format;
        switch (info.format) {
            case SPA_VIDEO_FORMAT_BGRx: format = PixelFormat::BGRX; break;
            case SPA_VIDEO_FORMAT_BGRA: format = PixelFormat::BGRA; break;
            case SPA_VIDEO_FORMAT_RGBx: format = PixelFormat::RGBX; break;
            case SPA_VIDEO_FORMAT_RGBA: format = PixelFormat::RGBA; break;
            default:
                self->sourceError_ = "PipeWire selected an unsupported pixel format.";
                self->sourceFailed_.store(true);
                return;
        }
        const int width = static_cast<int>(info.size.width);
        const int height = static_cast<int>(info.size.height);
        if (width < 2 || height < 2 || width > MAX_WIDTH || height > MAX_HEIGHT) {
            self->sourceError_ = "The selected screen resolution is outside the supported range (up to 1920×1080).";
            self->sourceFailed_.store(true);
            return;
        }
        self->pixelFormat_ = format;
        self->width_.store(width);
        self->height_.store(height);
        self->formatReady_.store(true);
    }

    static void onProcess(void* data) {
        auto* self = static_cast<PipeWireScreenCapture*>(data);
        pw_buffer* pwBuffer = pw_stream_dequeue_buffer(self->stream_);
        if (!pwBuffer) return;
        spa_buffer* buffer = pwBuffer->buffer;
        if (buffer && buffer->n_datas > 0) {
            spa_data& plane = buffer->datas[0];
            if (plane.data && plane.chunk && self->formatReady_.load()) {
                const int width = self->width_.load();
                const int height = self->height_.load();
                const int stride = plane.chunk->stride > 0 ? plane.chunk->stride : width * 4;
                const uint32_t offset = plane.chunk->offset;
                const uint32_t size = plane.chunk->size;
                const size_t needed = static_cast<size_t>(stride) * height;
                if (stride >= width * 4 && needed <= MAX_RAW_BYTES &&
                    offset <= plane.maxsize && size >= needed && offset + needed <= plane.maxsize) {
                    RawFrame frame;
                    frame.width = width;
                    frame.height = height;
                    frame.stride = stride;
                    frame.format = self->pixelFormat_;
                    frame.pts = monotonic90k();
                    frame.bytes.assign(static_cast<uint8_t*>(plane.data) + offset,
                                       static_cast<uint8_t*>(plane.data) + offset + needed);
                    self->push(std::move(frame));
                }
            }
        }
        pw_stream_queue_buffer(self->stream_, pwBuffer);
    }

    void closePipeWire() {
        if (pwThreadLoop_) {
            if (stream_) {
                if (loopStarted_) pw_thread_loop_lock(pwThreadLoop_);
                pw_stream_disconnect(stream_);
                spa_hook_remove(&streamListener_);
                pw_stream_destroy(stream_);
                stream_ = nullptr;
                if (loopStarted_) pw_thread_loop_unlock(pwThreadLoop_);
            }
            if (loopStarted_) {
                pw_thread_loop_stop(pwThreadLoop_);
                loopStarted_ = false;
            }
        }
        if (core_) { pw_core_disconnect(core_); core_ = nullptr; }
        if (context_) { pw_context_destroy(context_); context_ = nullptr; }
        if (pwThreadLoop_) { pw_thread_loop_destroy(pwThreadLoop_); pwThreadLoop_ = nullptr; }
        if (bus_ && !sessionPath_.empty()) {
            g_dbus_connection_call_sync(bus_, "org.freedesktop.portal.Desktop",
                sessionPath_.c_str(), "org.freedesktop.portal.Session", "Close",
                nullptr, nullptr, G_DBUS_CALL_FLAGS_NONE, 3000, nullptr, nullptr);
            sessionPath_.clear();
        }
        if (bus_) { g_object_unref(bus_); bus_ = nullptr; }
    }

    GDBusConnection* bus_ = nullptr;
    std::string sessionPath_;
    pw_thread_loop* pwThreadLoop_ = nullptr;
    bool loopStarted_ = false;
    pw_context* context_ = nullptr;
    pw_core* core_ = nullptr;
    pw_stream* stream_ = nullptr;
    spa_hook streamListener_{};
    std::atomic<bool> formatReady_{false};
    std::atomic<bool> sourceFailed_{false};
    std::string sourceError_;
    std::atomic<int> width_{0};
    std::atomic<int> height_{0};
    PixelFormat pixelFormat_ = PixelFormat::BGRX;
};

class V4L2Capture : public Capture {
public:
    explicit V4L2Capture(const std::string& requested) : Capture(false), device_(requested) {}
    ~V4L2Capture() override { stop(); closeDevice(); }

    void start() {
        openDevice();
        startWorker();
        sourceThread_ = std::thread([this] { captureLoop(); });
    }

protected:
    void stopSource() override { sourceStop_.store(true); }

private:
    struct Buffer { void* start = MAP_FAILED; size_t length = 0; };

    static bool ioctlRetry(int fd, unsigned long request, void* arg) {
        int result;
        do { result = ioctl(fd, request, arg); } while (result == -1 && errno == EINTR);
        return result >= 0;
    }

    void openDevice() {
        std::vector<std::string> candidates;
        if (!device_.empty()) candidates.push_back(device_);
        else for (int i = 0; i < 16; ++i) candidates.push_back("/dev/video" + std::to_string(i));

        for (const auto& path : candidates) {
            const int fd = ::open(path.c_str(), O_RDWR | O_NONBLOCK | O_CLOEXEC);
            if (fd < 0) continue;
            v4l2_capability cap{};
            if (!ioctlRetry(fd, VIDIOC_QUERYCAP, &cap)) { ::close(fd); continue; }
            const uint32_t caps = (cap.capabilities & V4L2_CAP_DEVICE_CAPS) ? cap.device_caps : cap.capabilities;
            if (!(caps & V4L2_CAP_VIDEO_CAPTURE) || !(caps & V4L2_CAP_STREAMING)) {
                ::close(fd); continue;
            }

            v4l2_format format{};
            format.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            format.fmt.pix.width = 1280;
            format.fmt.pix.height = 720;
            format.fmt.pix.field = V4L2_FIELD_ANY;
            const std::array<uint32_t, 4> formats = {
                V4L2_PIX_FMT_YUYV, V4L2_PIX_FMT_NV12, V4L2_PIX_FMT_RGB24, V4L2_PIX_FMT_BGR24
            };
            bool configured = false;
            for (uint32_t pixelFormat : formats) {
                format.fmt.pix.pixelformat = pixelFormat;
                if (ioctlRetry(fd, VIDIOC_S_FMT, &format) &&
                    format.fmt.pix.width >= 2 && format.fmt.pix.height >= 2 &&
                    format.fmt.pix.width <= MAX_WIDTH && format.fmt.pix.height <= MAX_HEIGHT &&
                    !(format.fmt.pix.width & 1) && !(format.fmt.pix.height & 1) &&
                    format.fmt.pix.pixelformat == pixelFormat) {
                    configured = true;
                    break;
                }
            }
            if (!configured) { ::close(fd); continue; }

            fd_ = fd;
            width_ = static_cast<int>(format.fmt.pix.width);
            height_ = static_cast<int>(format.fmt.pix.height);
            stride_ = static_cast<int>(format.fmt.pix.bytesperline);
            pixelFormat_ = format.fmt.pix.pixelformat == V4L2_PIX_FMT_YUYV ? PixelFormat::YUYV :
                format.fmt.pix.pixelformat == V4L2_PIX_FMT_NV12 ? PixelFormat::NV12 :
                format.fmt.pix.pixelformat == V4L2_PIX_FMT_RGB24 ? PixelFormat::RGB24 : PixelFormat::BGR24;
            sizeImage_ = format.fmt.pix.sizeimage;
            require(sizeImage_ > 0 && sizeImage_ <= MAX_RAW_BYTES,
                    "The selected camera returned an invalid frame size.");

            v4l2_requestbuffers request{};
            request.count = 4;
            request.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            request.memory = V4L2_MEMORY_MMAP;
            require(ioctlRetry(fd_, VIDIOC_REQBUFS, &request) && request.count >= 2,
                    "The camera does not support streaming video buffers.");
            buffers_.resize(request.count);
            for (uint32_t i = 0; i < request.count; ++i) {
                v4l2_buffer buffer{};
                buffer.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
                buffer.memory = V4L2_MEMORY_MMAP;
                buffer.index = i;
                require(ioctlRetry(fd_, VIDIOC_QUERYBUF, &buffer), "Could not query a camera video buffer.");
                buffers_[i].length = buffer.length;
                buffers_[i].start = mmap(nullptr, buffer.length, PROT_READ | PROT_WRITE, MAP_SHARED, fd_, buffer.m.offset);
                require(buffers_[i].start != MAP_FAILED, "Could not map a camera video buffer.");
                require(ioctlRetry(fd_, VIDIOC_QBUF, &buffer), "Could not queue a camera video buffer.");
            }
            v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            require(ioctlRetry(fd_, VIDIOC_STREAMON, &type), "Could not start camera capture.");
            streaming_ = true;
            return;
        }
        throw std::runtime_error(device_.empty()
            ? "No usable V4L2 camera was found. Connect a camera and check its permissions."
            : "Could not open the selected V4L2 camera. Check its permissions and format support.");
    }

    void captureLoop() {
        while (!sourceStop_.load()) {
            pollfd descriptor{fd_, POLLIN, 0};
            const int ready = ::poll(&descriptor, 1, 300);
            if (ready <= 0) continue;
            if (descriptor.revents & (POLLERR | POLLHUP | POLLNVAL)) break;

            v4l2_buffer buffer{};
            buffer.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            buffer.memory = V4L2_MEMORY_MMAP;
            if (!ioctlRetry(fd_, VIDIOC_DQBUF, &buffer)) continue;
            if (buffer.index < buffers_.size() && buffer.bytesused > 0 &&
                buffer.bytesused <= buffers_[buffer.index].length) {
                RawFrame frame;
                frame.width = width_;
                frame.height = height_;
                frame.stride = stride_ > 0 ? stride_ :
                    (pixelFormat_ == PixelFormat::YUYV ? width_ * 2 :
                     pixelFormat_ == PixelFormat::NV12 ? width_ : width_ * 3);
                frame.format = pixelFormat_;
                frame.pts = monotonic90k();
                auto* begin = static_cast<uint8_t*>(buffers_[buffer.index].start);
                frame.bytes.assign(begin, begin + buffer.bytesused);
                push(std::move(frame));
            }
            ioctlRetry(fd_, VIDIOC_QBUF, &buffer);
        }
    }

    void closeDevice() {
        if (fd_ >= 0) {
            if (streaming_) {
                v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
                ioctlRetry(fd_, VIDIOC_STREAMOFF, &type);
                streaming_ = false;
            }
            for (auto& buffer : buffers_) {
                if (buffer.start != MAP_FAILED) munmap(buffer.start, buffer.length);
            }
            buffers_.clear();
            ::close(fd_);
            fd_ = -1;
        }
    }

    std::string device_;
    int fd_ = -1;
    int width_ = 0, height_ = 0, stride_ = 0;
    uint32_t sizeImage_ = 0;
    PixelFormat pixelFormat_ = PixelFormat::YUYV;
    bool streaming_ = false;
    std::vector<Buffer> buffers_;
};

std::mutex handlesMutex;
std::map<jlong, std::shared_ptr<Capture>> handles;
std::atomic<jlong> nextHandle{1};

jlong addHandle(std::shared_ptr<Capture> capture) {
    const jlong id = nextHandle.fetch_add(1);
    std::lock_guard<std::mutex> guard(handlesMutex);
    handles.emplace(id, std::move(capture));
    return id;
}

std::shared_ptr<Capture> getHandle(jlong id) {
    std::lock_guard<std::mutex> guard(handlesMutex);
    auto found = handles.find(id);
    return found == handles.end() ? nullptr : found->second;
}

void throwJava(JNIEnv* env, const std::string& message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, message.c_str());
}

template <typename Result, typename Function>
Result checked(JNIEnv* env, Result fallback, Function fn) {
    try { return fn(); }
    catch (const std::exception& e) { throwJava(env, e.what()); }
    catch (...) { throwJava(env, "Unknown Linux video-capture error."); }
    return fallback;
}
} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_me_lampu_lampcord_shared_voice_NativeDesktopCapture_startScreen(JNIEnv* env, jobject) {
    return checked<jlong>(env, 0, []() -> jlong {
        auto capture = std::make_shared<PipeWireScreenCapture>();
        capture->start();
        return addHandle(capture);
    });
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_lampu_lampcord_shared_voice_NativeDesktopCapture_startCamera(JNIEnv* env, jobject, jstring device) {
    return checked<jlong>(env, 0, [&]() -> jlong {
        std::string path;
        if (device) {
            const char* value = env->GetStringUTFChars(device, nullptr);
            if (!value) throw std::bad_alloc();
            path = value;
            env->ReleaseStringUTFChars(device, value);
        }
        auto capture = std::make_shared<V4L2Capture>(path);
        capture->start();
        return addHandle(capture);
    });
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_lampu_lampcord_shared_voice_NativeDesktopCapture_pollFrame(JNIEnv* env, jobject, jlong id) {
    return checked<jbyteArray>(env, nullptr, [&]() -> jbyteArray {
        auto capture = getHandle(id);
        if (!capture) return nullptr;
        EncodedFrame frame;
        if (!capture->poll(frame)) return nullptr;
        if (frame.bytes.empty() || frame.bytes.size() > 4u * 1024u * 1024u) return nullptr;
        std::vector<uint8_t> data(4 + frame.bytes.size());
        const uint32_t timestamp = static_cast<uint32_t>(frame.timestamp);
        data[0] = static_cast<uint8_t>((timestamp >> 24) & 0xff);
        data[1] = static_cast<uint8_t>((timestamp >> 16) & 0xff);
        data[2] = static_cast<uint8_t>((timestamp >> 8) & 0xff);
        data[3] = static_cast<uint8_t>(timestamp & 0xff);
        std::copy(frame.bytes.begin(), frame.bytes.end(), data.begin() + 4);
        jbyteArray result = env->NewByteArray(static_cast<jsize>(data.size()));
        if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(data.size()),
                                            reinterpret_cast<const jbyte*>(data.data()));
        return result;
    });
}

extern "C" JNIEXPORT void JNICALL
Java_me_lampu_lampcord_shared_voice_NativeDesktopCapture_requestKeyframe(JNIEnv* env, jobject, jlong id) {
    checked<int>(env, 0, [&]() { auto capture = getHandle(id); if (capture) capture->requestKeyframe(); return 0; });
}

extern "C" JNIEXPORT void JNICALL
Java_me_lampu_lampcord_shared_voice_NativeDesktopCapture_stop(JNIEnv* env, jobject, jlong id) {
    checked<int>(env, 0, [&]() {
        std::shared_ptr<Capture> capture;
        {
            std::lock_guard<std::mutex> guard(handlesMutex);
            auto found = handles.find(id);
            if (found != handles.end()) { capture = found->second; handles.erase(found); }
        }
        if (capture) capture->stop();
        return 0;
    });
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_lampu_lampcord_shared_voice_NativeDesktopCapture_selfTestEncoder(JNIEnv* env, jobject) {
    return checked<jboolean>(env, JNI_FALSE, []() -> jboolean {
        H264Encoder encoder(500);
        RawFrame frame;
        frame.width = 320;
        frame.height = 240;
        frame.stride = frame.width * 4;
        frame.format = PixelFormat::BGRX;
        frame.pts = 90000;
        frame.bytes.resize(static_cast<size_t>(frame.stride) * frame.height);
        for (int y = 0; y < frame.height; ++y) {
            for (int x = 0; x < frame.width; ++x) {
                auto* pixel = frame.bytes.data() + static_cast<size_t>(y) * frame.stride + x * 4;
                pixel[0] = static_cast<uint8_t>(x & 255);
                pixel[1] = static_cast<uint8_t>(y & 255);
                pixel[2] = 128;
                pixel[3] = 255;
            }
        }
        auto output = encoder.encode(frame, true);
        return output.size() > 16 && output[0] == 0 && output[1] == 0 &&
            output[2] == 0 && output[3] == 1 ? JNI_TRUE : JNI_FALSE;
    });
}
