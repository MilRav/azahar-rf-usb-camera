// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the misc/licenses/gplv2.txt file included.

#pragma once

#include <memory>
#include <string>
#include <vector>
#include <jni.h>
#include "common/common_types.h"
#include "core/frontend/camera/factory.h"
#include "core/frontend/camera/interface.h"
#include "core/hle/service/cam/cam.h"

namespace Camera::USB {

/**
 * A USB (UVC) webcam, talked to over USB by the frontend (UsbCameraHelper), for devices whose
 * system does not list USB cameras as cameras. It is what a camera setting of "usb" makes.
 *
 * The webcam is opened when a capture starts (with the USB permission dialog the first time,
 * which this waits for), not when the camera is made, and closed when the capture stops. Every
 * 3DS camera set to "usb" shows the same webcam. Without a frame (no webcam, no permission, or
 * none come yet) the camera gives black frames.
 */
class Interface final : public CameraInterface {
public:
    explicit Interface(const Service::CAM::Flip& flip);
    ~Interface() override;
    void StartCapture() override;
    void StopCapture() override;
    void SetResolution(const Service::CAM::Resolution& resolution) override;
    void SetFlip(Service::CAM::Flip flip) override;
    void SetEffect(Service::CAM::Effect effect) override {};
    void SetFormat(Service::CAM::OutputFormat format) override;
    void SetFrameRate(Service::CAM::FrameRate frame_rate) override {};
    std::vector<u16> ReceiveFrame() override;
    bool IsPreviewAvailable() override;

private:
    std::vector<u16> BlackFrame() const;
    std::vector<u16> ReceiveFrameImpl();

    Service::CAM::Resolution resolution{};

    // Flipping parameters. mirror = horizontal, invert = vertical.
    bool base_mirror{};
    bool base_invert{};
    bool mirror{};
    bool invert{};

    Service::CAM::OutputFormat format{Service::CAM::OutputFormat::YUV422};
    bool started{}; // Whether this camera holds the webcam open (UsbCameraHelper.start)

    // For the log: which camera this is, and the frames given to the game since the last report
    int id{};
    int frames_given{};
    int frames_black{};
    int frames_same{};
    u64 last_report_ms{};
    u32 last_hash{};
};

class Factory final : public CameraFactory {
public:
    std::unique_ptr<CameraInterface> Create(const std::string& config,
                                            const Service::CAM::Flip& flip) override;
};

void InitJNI(JNIEnv* env);
void CleanupJNI(JNIEnv* env);

} // namespace Camera::USB
