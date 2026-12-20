// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the misc/licenses/gplv2.txt file included.

#include <atomic>
#include <chrono>
#include <cstring>
#include <libyuv.h>
#include "common/logging/log.h"
#include "jni/camera/usb_camera.h"
#include "jni/id_cache.h"

static jclass s_usb_camera_helper_class;
static jmethodID s_usb_camera_start;
static jmethodID s_usb_camera_stop;
static jmethodID s_usb_camera_frame;

namespace Camera::USB {

static std::atomic<int> s_next_id{1};

static u64 NowMs() {
    return static_cast<u64>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now().time_since_epoch())
                                .count());
}

void InitJNI(JNIEnv* env) {
    s_usb_camera_helper_class = reinterpret_cast<jclass>(
        env->NewGlobalRef(env->FindClass("org/citra/citra_emu/camera/UsbCameraHelper")));
    s_usb_camera_start = env->GetStaticMethodID(s_usb_camera_helper_class, "start", "()Z");
    s_usb_camera_stop = env->GetStaticMethodID(s_usb_camera_helper_class, "stop", "()V");
    s_usb_camera_frame = env->GetStaticMethodID(s_usb_camera_helper_class, "frame", "()[B");
}

void CleanupJNI(JNIEnv* env) {
    env->DeleteGlobalRef(s_usb_camera_helper_class);
}

Interface::Interface(const Service::CAM::Flip& flip) : id{s_next_id++} {
    mirror = base_mirror =
        flip == Service::CAM::Flip::Horizontal || flip == Service::CAM::Flip::Reverse;
    invert = base_invert =
        flip == Service::CAM::Flip::Vertical || flip == Service::CAM::Flip::Reverse;
}

Interface::~Interface() {
    StopCapture();
}

void Interface::StartCapture() {
    if (started) {
        return;
    }
    JNIEnv* env = IDCache::GetEnvForThread();
    // (waits for the webcam to open, and for the user to answer the permission dialog)
    started = env->CallStaticBooleanMethod(s_usb_camera_helper_class, s_usb_camera_start);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        started = false;
    }
    if (!started) {
        LOG_WARNING(Service_CAM, "USB camera could not be started: black frames");
    } else {
        LOG_INFO(Service_CAM, "USB camera {}: capture started", id);
        last_report_ms = NowMs();
        frames_given = frames_black = frames_same = 0;
    }
}

void Interface::StopCapture() {
    if (!started) {
        return;
    }
    started = false;
    LOG_INFO(Service_CAM,
             "USB camera {}: capture stopped ({} frames, {} black since the last report)", id,
             frames_given, frames_black);
    JNIEnv* env = IDCache::GetEnvForThread();
    env->CallStaticVoidMethod(s_usb_camera_helper_class, s_usb_camera_stop);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
    }
}

void Interface::SetResolution(const Service::CAM::Resolution& resolution_) {
    resolution = resolution_;
}

void Interface::SetFlip(Service::CAM::Flip flip) {
    mirror = base_mirror ^
             (flip == Service::CAM::Flip::Horizontal || flip == Service::CAM::Flip::Reverse);
    invert =
        base_invert ^ (flip == Service::CAM::Flip::Vertical || flip == Service::CAM::Flip::Reverse);
}

void Interface::SetFormat(Service::CAM::OutputFormat format_) {
    format = format_;
}

std::vector<u16> Interface::BlackFrame() const {
    // (0x8000 twice is two black pixels in YUV422)
    return std::vector<u16>(std::size_t{resolution.width} * resolution.height,
                            format == Service::CAM::OutputFormat::RGB565 ? 0 : 0x8000);
}

std::vector<u16> Interface::ReceiveFrame() {
    std::vector<u16> out = ReceiveFrameImpl();
    if (started) {
        // A cheap fingerprint of the frame, to see in the log whether the picture changes
        u32 hash = 2166136261u;
        for (std::size_t i = 0; i < out.size(); i += 97) {
            hash = (hash ^ out[i]) * 16777619u;
        }
        if (hash == last_hash) {
            frames_same++;
        }
        last_hash = hash;
        frames_given++;
        const u64 now = NowMs();
        if (now - last_report_ms >= 10000) {
            LOG_INFO(Service_CAM,
                     "USB camera {}: {} frames to the game in {} s ({}x{}), {} black, {} the same "
                     "as the one before",
                     id, frames_given, (now - last_report_ms) / 1000, resolution.width,
                     resolution.height, frames_black, frames_same);
            frames_given = frames_black = frames_same = 0;
            last_report_ms = now;
        }
    }
    return out;
}

std::vector<u16> Interface::ReceiveFrameImpl() {
    if (!started || resolution.width == 0 || resolution.height == 0) {
        frames_black++;
        return BlackFrame();
    }

    // The newest frame: width and height (little-endian ints), then RGBA pixels
    JNIEnv* env = IDCache::GetEnvForThread();
    auto array = reinterpret_cast<jbyteArray>(
        env->CallStaticObjectMethod(s_usb_camera_helper_class, s_usb_camera_frame));
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        array = nullptr;
    }
    if (array == nullptr) {
        frames_black++;
        return BlackFrame();
    }
    const jsize length = env->GetArrayLength(array);
    std::vector<u8> frame(static_cast<std::size_t>(length));
    env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte*>(frame.data()));
    env->DeleteLocalRef(array);

    if (frame.size() < 8) {
        return BlackFrame();
    }
    s32 width{}, height{};
    std::memcpy(&width, frame.data(), 4);
    std::memcpy(&height, frame.data() + 4, 4);
    if (width <= 0 || height <= 0 ||
        frame.size() < 8 + std::size_t{static_cast<u32>(width)} * static_cast<u32>(height) * 4) {
        return BlackFrame();
    }
    const u8* pixels = frame.data() + 8;
    const int stride = width * 4;

    // Crop to the aspect ratio asked for (from the middle), then scale. libyuv's ARGB functions
    // only move whole 4-byte pixels here, so the RGBA order does not matter until the end.
    int crop_width{}, crop_height{};
    if (resolution.width * height > resolution.height * width) {
        crop_width = width;
        crop_height = width * resolution.height / resolution.width;
    } else {
        crop_height = height;
        crop_width = height * resolution.width / resolution.height;
    }
    const int crop_x = (width - crop_width) / 2;
    const int crop_y = (height - crop_height) / 2;

    const int out_width = resolution.width;
    const int out_height = resolution.height;
    const int out_stride = out_width * 4;
    std::vector<u8> scaled(static_cast<std::size_t>(out_stride) * out_height);
    libyuv::ARGBScale(pixels + crop_y * stride + crop_x * 4, stride, crop_width, crop_height,
                      scaled.data(), out_stride, out_width, out_height, libyuv::kFilterBilinear);

    if (mirror) {
        std::vector<u8> mirrored(scaled.size());
        libyuv::ARGBMirror(scaled.data(), out_stride, mirrored.data(), out_stride, out_width,
                           out_height);
        scaled.swap(mirrored);
    }

    // RGBA in memory is libyuv's ABGR: make it ARGB for the conversions below
    std::vector<u8> argb(scaled.size());
    libyuv::ABGRToARGB(scaled.data(), out_stride, argb.data(), out_stride, out_width, out_height);

    std::vector<u16> output(std::size_t{resolution.width} * resolution.height);
    if (format == Service::CAM::OutputFormat::RGB565) {
        libyuv::ARGBToRGB565(argb.data(), out_stride, reinterpret_cast<u8*>(output.data()),
                             out_width * 2, out_width, invert ? -out_height : out_height);
    } else {
        libyuv::ARGBToYUY2(argb.data(), out_stride, reinterpret_cast<u8*>(output.data()),
                           out_width * 2, out_width, invert ? -out_height : out_height);
    }
    return output;
}

bool Interface::IsPreviewAvailable() {
    return started;
}

std::unique_ptr<CameraInterface> Factory::Create(const std::string& config,
                                                 const Service::CAM::Flip& flip) {
    // (Nothing is opened here: a game makes its cameras long before it captures, see
    // StillImage::Interface)
    return std::make_unique<Interface>(flip);
}

} // namespace Camera::USB
