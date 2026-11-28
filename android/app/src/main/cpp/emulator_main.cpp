#include "bootstrap.hpp"
#include "cheevos_session.hpp"
#include "ipl_select.hpp"
#include "savestate_file.hpp"

#include "audio_system.hpp"
#include "rewind_buffer.hpp"
#include "rom_loader.hpp"
#include "xbrz6x_shader.hpp"

#include <GLES3/gl31.h>

#include <ymir/core/hash.hpp>
#include <ymir/db/game_db.hpp>
#include <ymir/hw/cart/cart.hpp>
#include <ymir/hw/scsp/scsp.hpp>
#include <ymir/hw/smpc/peripheral/peripheral_report.hpp>
#include <ymir/hw/vdp/renderer/vdp_renderer_base.hpp>
#include <ymir/hw/vdp/vdp.hpp>
#include <ymir/media/loader/loader.hpp>
#include <ymir/sys/saturn.hpp>
#include <ymir/util/bit_ops.hpp>
#include <ymir/util/callback.hpp>

#include <SDL3/SDL.h>
#include <SDL3/SDL_main.h>

#include <cereal/archives/portable_binary.hpp>
#include <jni.h>
#include <serdes/cereal_savestate.hpp>
#include <stb_image_write.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <charconv>
#include <cmath>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <system_error>
#include <utility>
#include <vector>

namespace neonsaturn::android {

using ymir::peripheral::Button;

class EmulatorApp;

namespace {

struct ActionResult {
    bool success = false;
    std::string message;
};

constexpr std::uint32_t kTouchButtonA = 1u << 0u;
constexpr std::uint32_t kTouchButtonB = 1u << 1u;
constexpr std::uint32_t kTouchButtonC = 1u << 2u;
constexpr std::uint32_t kTouchButtonX = 1u << 3u;
constexpr std::uint32_t kTouchButtonY = 1u << 4u;
constexpr std::uint32_t kTouchButtonZ = 1u << 5u;
constexpr std::uint32_t kTouchButtonL = 1u << 6u;
constexpr std::uint32_t kTouchButtonR = 1u << 7u;
constexpr std::uint32_t kTouchButtonStart = 1u << 8u;
// Physical controllers only: the touch overlay reports directions separately. Matches ControllerMapping.kt.
constexpr std::uint32_t kPadButtonUp = 1u << 9u;
constexpr std::uint32_t kPadButtonDown = 1u << 10u;
constexpr std::uint32_t kPadButtonLeft = 1u << 11u;
constexpr std::uint32_t kPadButtonRight = 1u << 12u;

std::mutex g_activeAppMutex;
EmulatorApp *g_activeApp = nullptr;

// Portrait: the free band between the touch controls' top row and the rest, as fractions of the surface height. The
// touch overlay reports it, possibly before the emulator exists; negative means no band (center the image).
std::atomic<float> g_gameBandTop{-1.0f};
std::atomic<float> g_gameBandBottom{-1.0f};

// Persistent SMPC data file format, matching apps/ymir-sdl3 PersistenceService.
// ymir-core no longer does this I/O itself; frontends own the file.
constexpr std::uint8_t kPersistentSMPCDataVersion = 0x01;

bool LoadPersistentSMPCData(const std::filesystem::path &path, ymir::smpc::PersistentSMPCData &data,
                            std::error_code &error) {
    error.clear();

    std::ifstream in{path, std::ios::binary};
    if (!in) {
        error.assign(errno, std::generic_category());
        return false;
    }

    const int version = in.get();
    if (version != kPersistentSMPCDataVersion) {
        return false;
    }
    in.seekg(3, std::ios::cur); // skip 3 reserved bytes

    std::array<uint8, 4> smem{};
    bool ste{};
    uint64 rtcOffset{};
    uint64 rtcTimestamp{};

    in.read((char *)smem.data(), sizeof(smem));
    in.read((char *)&ste, sizeof(ste));
    in.read((char *)&rtcOffset, sizeof(rtcOffset));
    in.read((char *)&rtcTimestamp, sizeof(rtcTimestamp));
    if (!in) {
        return false;
    }

    data.SMEM = smem;
    data.STE = ste;
    data.rtc.offset = bit::little_endian_swap(rtcOffset);
    data.rtc.timestamp = bit::little_endian_swap(rtcTimestamp);
    return true;
}

bool SavePersistentSMPCData(const std::filesystem::path &path, const ymir::smpc::PersistentSMPCData &data,
                            std::error_code &error) {
    error.clear();

    std::ofstream out{path, std::ios::binary};
    if (!out) {
        error.assign(errno, std::generic_category());
        return false;
    }

    out.put(kPersistentSMPCDataVersion);
    out.put(0x00); // reserved for future expansion
    out.put(0x00); // reserved for future expansion
    out.put(0x00); // reserved for future expansion

    const uint64 rtcOffset = bit::little_endian_swap<uint64>(data.rtc.offset);
    const uint64 rtcTimestamp = bit::little_endian_swap<uint64>(data.rtc.timestamp);

    out.write((const char *)data.SMEM.data(), sizeof(data.SMEM));
    out.write((const char *)&data.STE, sizeof(data.STE));
    out.write((const char *)&rtcOffset, sizeof(rtcOffset));
    out.write((const char *)&rtcTimestamp, sizeof(rtcTimestamp));
    if (!out) {
        error.assign(errno, std::generic_category());
        return false;
    }
    return true;
}

std::string_view ArgValue(std::string_view argument, std::string_view prefix) {
    if (!argument.starts_with(prefix)) {
        return {};
    }
    return argument.substr(prefix.size());
}

bool ParseBoolArg(std::string_view value) {
    return value == "1" || value == "true" || value == "yes" || value == "on";
}

int ParseUpscaleFilter(std::string_view value) {
    int filter = 0;
    const auto *begin = value.data();
    const auto *end = begin + value.size();
    const auto result = std::from_chars(begin, end, filter);
    if (result.ec != std::errc{}) {
        return 0;
    }
    return std::clamp(filter, 0, 1);
}

int ParseResolutionScale(std::string_view value) {
    int scale = 0;
    const auto *begin = value.data();
    const auto *end = begin + value.size();
    const auto result = std::from_chars(begin, end, scale);
    if (result.ec != std::errc{}) {
        return 0;
    }
    return std::clamp(scale, 0, static_cast<int>(ymir::vdp::VulkanVDPRenderer::kMaxResolutionScale));
}

BootstrapConfig BootstrapConfigFromArgs(int argc, char **argv) {
    BootstrapConfig config = GetBootstrapConfig();
    for (int index = 0; index < argc; ++index) {
        const std::string_view argument = argv[index] == nullptr ? std::string_view{} : std::string_view{argv[index]};
        if (const auto value = ArgValue(argument, "--ipl="); !value.empty()) {
            config.iplPath.assign(value);
        } else if (const auto value = ArgValue(argument, "--ipl-dir="); !value.empty()) {
            config.iplDir.assign(value);
        } else if (const auto value = ArgValue(argument, "--cdb="); !value.empty()) {
            config.cdbPath.assign(value);
        } else if (const auto value = ArgValue(argument, "--disc="); !value.empty()) {
            config.discPath.assign(value);
        } else if (const auto value = ArgValue(argument, "--data-root="); !value.empty()) {
            config.dataRoot.assign(value);
        } else if (const auto value = ArgValue(argument, "--gamecontrollerdb="); !value.empty()) {
            config.gameControllerDbPath.assign(value);
        } else if (const auto value = ArgValue(argument, "--aspect-ratio="); !value.empty()) {
            config.aspectRatio.assign(value);
        } else if (const auto value = ArgValue(argument, "--texture-filter="); !value.empty()) {
            config.textureFilter.assign(value);
        } else if (const auto value = ArgValue(argument, "--upscale-filter="); !value.empty()) {
            config.upscaleFilter = ParseUpscaleFilter(value);
        } else if (const auto value = ArgValue(argument, "--resolution-scale="); !value.empty()) {
            config.resolutionScale = ParseResolutionScale(value);
        } else if (const auto value = ArgValue(argument, "--deinterlace="); !value.empty()) {
            config.deinterlace = ParseBoolArg(value);
        } else if (const auto value = ArgValue(argument, "--transparent-meshes="); !value.empty()) {
            config.transparentMeshes = ParseBoolArg(value);
        } else if (const auto value = ArgValue(argument, "--rewind="); !value.empty()) {
            config.rewindEnabled = ParseBoolArg(value);
        } else if (const auto value = ArgValue(argument, "--analog-pad="); !value.empty()) {
            config.analogPad = ParseBoolArg(value);
        } else if (const auto value = ArgValue(argument, "--cartridge="); !value.empty()) {
            config.cartridge.assign(value);
        } else if (const auto value = ArgValue(argument, "--cheevos-user="); !value.empty()) {
            config.cheevosUser.assign(value);
        } else if (const auto value = ArgValue(argument, "--cheevos-token="); !value.empty()) {
            config.cheevosToken.assign(value);
        }
    }
    return config;
}

void SetActiveApp(EmulatorApp *app) {
    std::scoped_lock lock{g_activeAppMutex};
    g_activeApp = app;
}

EmulatorApp *GetActiveApp() {
    std::scoped_lock lock{g_activeAppMutex};
    return g_activeApp;
}

[[nodiscard]] bool IsButtonPressed(Button buttons, Button button) {
    return static_cast<std::uint16_t>(buttons & button) == 0;
}

[[nodiscard]] float ClampAnalog(float value) {
    return std::clamp(value, -1.0f, 1.0f);
}

[[nodiscard]] float ApplyDeadZone(float value, float deadZone = 0.12f) {
    return std::abs(value) < deadZone ? 0.0f : ClampAnalog(value);
}

[[nodiscard]] std::uint8_t FloatToAnalogAxis(float value) {
    const float clamped = ClampAnalog(value);
    return static_cast<std::uint8_t>(std::lround((clamped + 1.0f) * 127.5f));
}

[[nodiscard]] float StrongerAnalogValue(float lhs, float rhs) {
    return std::abs(rhs) > std::abs(lhs) ? rhs : lhs;
}

} // namespace

class EmulatorApp {
public:
    explicit EmulatorApp(BootstrapConfig config)
        : m_config(std::move(config)) {}

    void SetPaused(bool paused) {
        if (m_paused.exchange(paused) == paused) {
            return;
        }

        ResetInputs();
        SetRewind(false);

        // The emulator thread paces itself by blocking in the audio callback until the device
        // drains the buffer, and it does so while holding m_coreMutex mid-frame. A stopped device
        // never drains, so without going silent first that thread would wait forever and every
        // save/load (which needs the lock) would hang the UI. Silence releases the wait, the
        // frame completes, and the run loop then parks on m_paused.
        m_audioSystem.SetSilent(paused);

        if (paused) {
            if (m_audioStarted && m_audioSystem.IsRunning()) {
                m_audioSystem.Stop();
            }
        } else if (m_audioStarted && !m_audioSystem.IsRunning()) {
            m_audioSystem.Start();
        }
    }

    void WritePersistentSMPCData(const ymir::smpc::PersistentSMPCData &data) {
        if (m_config.dataRoot.empty()) {
            return;
        }
        std::error_code error{};
        if (!SavePersistentSMPCData(StateDirectory() / "smpc.bin", data, error) && error) {
            SDL_Log("SMPC persistent save warning: %s", error.message().c_str());
        }
    }

    [[nodiscard]] ActionResult SaveStateToSlot(std::size_t slotIndex) {
        if (slotIndex >= kSaveStateSlotCount) {
            return {.success = false, .message = "Invalid save state slot"};
        }
        const std::string slotName = "Slot " + std::to_string(slotIndex + 1);

        try {
            std::scoped_lock lock{m_coreMutex};

            auto state = std::make_unique<ymir::savestate::SaveState>();
            m_saturn.SaveState(*state);

            std::error_code error{};
            const auto gameStatesPath = SaveStatesDirectory(state->discHash);
            std::filesystem::create_directories(gameStatesPath, error);
            if (error) {
                SDL_Log("Save state: cannot create %s: %s", gameStatesPath.c_str(), error.message().c_str());
                return {.success = false, .message = "Could not prepare save state storage"};
            }

            const auto statePath = SaveStatePath(gameStatesPath, slotIndex);
            const bool written =
                WriteFileAtomically(statePath, [&](std::ostream &out) { WriteSaveStateFile(out, *state); });
            if (!written) {
                return {.success = false, .message = "Could not write " + slotName};
            }
            cheevos::AfterSaveState(statePath.string());

            // The thumbnail is cosmetic; a failure must not fail the save, but a stale one
            // from an older state would be misleading, so drop it.
            const auto thumbnailPath = ThumbnailPath(gameStatesPath, slotIndex);
            if (!WriteThumbnail(thumbnailPath)) {
                std::filesystem::remove(thumbnailPath, error);
            }

            return {.success = true, .message = "State saved to " + slotName};
        } catch (const std::exception &e) {
            SDL_Log("Save state to slot %zu failed: %s", slotIndex, e.what());
            return {.success = false, .message = std::string{"Save failed: "} + e.what()};
        } catch (...) {
            SDL_Log("Save state to slot %zu failed", slotIndex);
            return {.success = false, .message = "Save failed"};
        }
    }

    [[nodiscard]] ActionResult LoadStateFromSlot(std::size_t slotIndex) {
        if (slotIndex >= kSaveStateSlotCount) {
            return {.success = false, .message = "Invalid save state slot"};
        }
        const std::string slotName = "Slot " + std::to_string(slotIndex + 1);

        try {
            std::scoped_lock lock{m_coreMutex};

            const auto discHash = m_saturn.GetDiscHash();
            const auto statePath = SaveStatePath(SaveStatesDirectory(discHash), slotIndex);
            std::error_code existsError{};
            if (!std::filesystem::is_regular_file(statePath, existsError)) {
                return {.success = false, .message = slotName + " is empty"};
            }

            auto state = std::make_unique<ymir::savestate::SaveState>();
            ReadSaveStateFile(statePath, *state);

            if (!state->ValidateDiscHash(discHash)) {
                SDL_Log("Load state: %s has a different disc hash", statePath.c_str());
                return {.success = false, .message = slotName + " belongs to a different game"};
            }

            if (!m_saturn.LoadState(*state, true)) {
                SDL_Log("Load state: core rejected %s", statePath.c_str());
                return {.success = false, .message = "Could not load " + slotName};
            }

            cheevos::AfterLoadState(statePath.string());
            ResetInputs();
            // The recorded timeline no longer connects to the state we just jumped to.
            m_rewindBuffer.Reset();
            return {.success = true, .message = "State loaded from " + slotName};
        } catch (const std::exception &e) {
            SDL_Log("Load state from slot %zu failed: %s", slotIndex, e.what());
            return {.success = false, .message = std::string{"Load failed: "} + e.what()};
        } catch (...) {
            SDL_Log("Load state from slot %zu failed", slotIndex);
            return {.success = false, .message = "Load failed"};
        }
    }

    /// Directory holding the current game's save state slots and thumbnails, or empty if
    /// no game is loaded yet.
    [[nodiscard]] std::string CurrentSaveStatesDirectory() {
        std::scoped_lock lock{m_coreMutex};
        if (!m_coreInitialized) {
            return {};
        }
        return SaveStatesDirectory(m_saturn.GetDiscHash()).string();
    }

    void RequestStop() {
        ResetInputs();
        m_running = false;
        SDL_Event quit_event{};
        quit_event.type = SDL_EVENT_QUIT;
        SDL_PushEvent(&quit_event);
    }

    /// Swaps the port 1 controller between the 3D Control Pad and the standard Control Pad.
    /// Safe while a game is running: frames step under m_coreMutex.
    void SetAnalogPad(bool analog) {
        std::scoped_lock lock{m_coreMutex};
        if (m_config.analogPad == analog) {
            return;
        }
        m_config.analogPad = analog;
        ConnectPort1Pad();
    }

    void SetTouchControls(std::uint32_t buttonMask, int dpadX, int dpadY, float analogX, float analogY) {
        std::scoped_lock lock{m_inputMutex};

        m_touchButtons = Button::Default;
        SetButtonState(m_touchButtons, Button::A, (buttonMask & kTouchButtonA) != 0);
        SetButtonState(m_touchButtons, Button::B, (buttonMask & kTouchButtonB) != 0);
        SetButtonState(m_touchButtons, Button::C, (buttonMask & kTouchButtonC) != 0);
        SetButtonState(m_touchButtons, Button::X, (buttonMask & kTouchButtonX) != 0);
        SetButtonState(m_touchButtons, Button::Y, (buttonMask & kTouchButtonY) != 0);
        SetButtonState(m_touchButtons, Button::Z, (buttonMask & kTouchButtonZ) != 0);
        SetButtonState(m_touchButtons, Button::L, (buttonMask & kTouchButtonL) != 0);
        SetButtonState(m_touchButtons, Button::R, (buttonMask & kTouchButtonR) != 0);
        SetButtonState(m_touchButtons, Button::Start, (buttonMask & kTouchButtonStart) != 0);

        m_touchDpadX = std::clamp(dpadX, -1, 1);
        m_touchDpadY = std::clamp(dpadY, -1, 1);
        m_touchAnalogX = ClampAnalog(analogX);
        m_touchAnalogY = ClampAnalog(analogY);
        RebuildTouchDirections();
    }

    /// Physical controllers are read on the Java side, where the player's button mapping is applied, and arrive here
    /// as Saturn buttons (kTouchButton* plus kPadButton* directions) and the left stick.
    void SetGamepadState(std::uint32_t buttonMask, float stickX, float stickY) {
        static constexpr float kDirectionThreshold = 0.45f;
        std::scoped_lock lock{m_inputMutex};

        m_padStickX = ApplyDeadZone(stickX);
        m_padStickY = ApplyDeadZone(stickY);

        m_padButtons = Button::Default;
        SetButtonState(m_padButtons, Button::A, (buttonMask & kTouchButtonA) != 0);
        SetButtonState(m_padButtons, Button::B, (buttonMask & kTouchButtonB) != 0);
        SetButtonState(m_padButtons, Button::C, (buttonMask & kTouchButtonC) != 0);
        SetButtonState(m_padButtons, Button::X, (buttonMask & kTouchButtonX) != 0);
        SetButtonState(m_padButtons, Button::Y, (buttonMask & kTouchButtonY) != 0);
        SetButtonState(m_padButtons, Button::Z, (buttonMask & kTouchButtonZ) != 0);
        SetButtonState(m_padButtons, Button::L, (buttonMask & kTouchButtonL) != 0);
        SetButtonState(m_padButtons, Button::R, (buttonMask & kTouchButtonR) != 0);
        SetButtonState(m_padButtons, Button::Start, (buttonMask & kTouchButtonStart) != 0);
        SetButtonState(
            m_padButtons, Button::Up, (buttonMask & kPadButtonUp) != 0 || m_padStickY <= -kDirectionThreshold);
        SetButtonState(
            m_padButtons, Button::Down, (buttonMask & kPadButtonDown) != 0 || m_padStickY >= kDirectionThreshold);
        SetButtonState(
            m_padButtons, Button::Left, (buttonMask & kPadButtonLeft) != 0 || m_padStickX <= -kDirectionThreshold);
        SetButtonState(
            m_padButtons, Button::Right, (buttonMask & kPadButtonRight) != 0 || m_padStickX >= kDirectionThreshold);
    }

    // Rewind is an emulator action rather than a Saturn button, so it is pushed separately
    // from the pad state and read directly by the run loop.
    void SetRewind(bool rewind) {
        m_rewindRequested.store(rewind);
    }

    int Run() {
        SDL_SetHint(SDL_HINT_ANDROID_TRAP_BACK_BUTTON, "1");

        if (!SDL_Init(SDL_INIT_VIDEO | SDL_INIT_AUDIO | SDL_INIT_EVENTS)) {
            SDL_Log("SDL_Init failed: %s", SDL_GetError());
            return 1;
        }

        if (!CreateWindowAndRenderer()) {
            Shutdown();
            return 1;
        }

        if (!InitializeAudio()) {
            Shutdown();
            return 1;
        }

        if (!InitializeCore()) {
            Shutdown();
            return 1;
        }

        SetActiveApp(this);

        while (m_running.load()) {
            SDL_Event event{};
            if (m_paused.load()) {
                if (SDL_WaitEventTimeout(&event, 16)) {
                    HandleEvent(event);
                    while (SDL_PollEvent(&event)) {
                        HandleEvent(event);
                    }
                }
                continue;
            }

            while (SDL_PollEvent(&event)) {
                HandleEvent(event);
            }

            if (!m_running.load()) {
                break;
            }

            {
                std::scoped_lock lock{m_coreMutex};
                if (!m_running.load() || m_paused.load()) {
                    continue;
                }
                StepEmulatedFrame();
            }
            Present();
        }

        Shutdown();
        return 0;
    }

private:
    static constexpr int kAudioSampleRate = 44100;
    static constexpr SDL_AudioFormat kAudioFormat = SDL_AUDIO_S16;
    static constexpr int kAudioChannels = 2;
    static constexpr std::uint32_t kAudioBufferFrames = 512;

    // 5 seconds of rewind at 60 fps. Every retained frame is an LZ4-compressed XOR delta
    // of a multi-megabyte save state, so the desktop's 60 second ring would risk hundreds
    // of megabytes on a phone.
    static constexpr std::size_t kRewindFrameCapacity = 5 * 60;

    static constexpr int kUpscaleFilterOff = 0;

    // Slots are 0-based on disk ("0.savestate") and shown to the user as 1-10.
    static constexpr std::size_t kSaveStateSlotCount = 10;

    BootstrapConfig m_config;
    ymir::Saturn m_saturn{};
    app::AudioSystem m_audioSystem{};
    app::RewindBuffer m_rewindBuffer{kRewindFrameCapacity};

    SDL_Window *m_window = nullptr;
    SDL_Renderer *m_renderer = nullptr;
    SDL_Texture *m_texture = nullptr;

    // GL presenter, used only when an upscaling filter is selected.
    SDL_GLContext m_glContext = nullptr;
    GLuint m_glProgram = 0;
    GLuint m_glTexture = 0;
    GLuint m_glVao = 0;
    GLuint m_glVbo = 0;
    GLint m_uniTexture = -1;
    GLint m_uniDrawingSize = -1;
    GLint m_uniTextureSize = -1;
    std::uint32_t m_glTexWidth = 0;
    std::uint32_t m_glTexHeight = 0;

    std::mutex m_coreMutex{};
    std::mutex m_inputMutex{};

    /// Copy of the last software-rendered frame. The software renderer reuses its buffer for the next frame.
    std::vector<std::uint32_t> m_framebuffer;
    /// Pixels of the last completed frame: either m_framebuffer, or the Vulkan renderer's readback buffer, which
    /// stays untouched until two more frames have been delivered, so it is read in place without a copy.
    const std::uint32_t *m_framePixels = nullptr;
    std::uint32_t m_frameWidth = 320;
    std::uint32_t m_frameHeight = 224;
    std::uint32_t m_textureWidth = 0;
    std::uint32_t m_textureHeight = 0;
    bool m_frameDirty = false;
    /// Internal resolution of the active renderer: 0 = software renderer, 1-4 = Vulkan renderer.
    int m_activeResolutionScale = 0;
    std::atomic_bool m_running = true;
    std::atomic_bool m_paused = false;
    std::atomic_bool m_rewindRequested = false;
    bool m_audioStarted = false;
    bool m_coreInitialized = false; // guarded by m_coreMutex

    Button m_physicalButtons = Button::Default;
    Button m_touchButtons = Button::Default;
    Button m_padButtons = Button::Default;
    bool m_physicalDpadUp = false;
    bool m_physicalDpadDown = false;
    bool m_physicalDpadLeft = false;
    bool m_physicalDpadRight = false;
    float m_padStickX = 0.0f;
    float m_padStickY = 0.0f;
    int m_touchDpadX = 0;
    int m_touchDpadY = 0;
    float m_touchAnalogX = 0.0f;
    float m_touchAnalogY = 0.0f;

    std::filesystem::path StateDirectory() const {
        return std::filesystem::path{m_config.dataRoot} / "state";
    }

    std::filesystem::path SavesDirectory() const {
        return std::filesystem::path{m_config.dataRoot} / "saves";
    }

    std::filesystem::path SaveStatesRootDirectory() const {
        return StateDirectory() / "savestates";
    }

    std::filesystem::path SaveStatesDirectory(const ymir::XXH128Hash &discHash) const {
        return SaveStatesRootDirectory() / ymir::ToString(discHash);
    }

    static std::filesystem::path SaveStatePath(const std::filesystem::path &dir, std::size_t slotIndex) {
        return dir / (std::to_string(slotIndex) + ".savestate");
    }

    static std::filesystem::path ThumbnailPath(const std::filesystem::path &dir, std::size_t slotIndex) {
        return dir / (std::to_string(slotIndex) + ".png");
    }

    /// Writes through a temporary file and renames it into place, so a failed or interrupted
    /// write never destroys the state already in the slot.
    template <typename TFnWrite>
    static bool WriteFileAtomically(const std::filesystem::path &path, TFnWrite &&write) {
        auto tempPath = path;
        tempPath += ".tmp";

        std::error_code error{};
        {
            std::ofstream out{tempPath, std::ios::binary | std::ios::trunc};
            if (!out) {
                SDL_Log("Cannot open %s for writing", tempPath.c_str());
                return false;
            }
            write(out);
            out.flush();
            if (!out) {
                SDL_Log("Failed writing %s", tempPath.c_str());
                out.close();
                std::filesystem::remove(tempPath, error);
                return false;
            }
        }

        std::filesystem::rename(tempPath, path, error);
        if (error) {
            SDL_Log("Cannot move %s into place: %s", tempPath.c_str(), error.message().c_str());
            std::filesystem::remove(tempPath, error);
            return false;
        }
        return true;
    }

    /// Saves the last emulated frame as a PNG, resampled to the display aspect ratio: Saturn
    /// pixels are not square, so e.g. a 320x224 frame is meant to be seen at 4:3.
    bool WriteThumbnail(const std::filesystem::path &path) const {
        if (m_framePixels == nullptr || m_frameWidth == 0 || m_frameHeight == 0) {
            return false;
        }

        const double aspect = m_config.aspectRatio == "16:9" ? 16.0 / 9.0 : 4.0 / 3.0;
        const auto outWidth =
            std::max(m_frameWidth, static_cast<std::uint32_t>(std::lround(m_frameHeight * aspect)));
        const auto outHeight = static_cast<std::uint32_t>(std::lround(outWidth / aspect));

        // Framebuffer pixels are XBGR8888: R in the low byte.
        std::vector<std::uint8_t> rgb(static_cast<std::size_t>(outWidth) * outHeight * 3);
        std::uint8_t *dst = rgb.data();
        for (std::uint32_t y = 0; y < outHeight; ++y) {
            const std::uint32_t *srcRow =
                &m_framePixels[static_cast<std::size_t>(y * m_frameHeight / outHeight) * m_frameWidth];
            for (std::uint32_t x = 0; x < outWidth; ++x) {
                const std::uint32_t pixel = srcRow[x * m_frameWidth / outWidth];
                *dst++ = static_cast<std::uint8_t>(pixel);
                *dst++ = static_cast<std::uint8_t>(pixel >> 8u);
                *dst++ = static_cast<std::uint8_t>(pixel >> 16u);
            }
        }

        return WriteFileAtomically(path, [&](std::ostream &out) {
            const auto writeToStream = [](void *context, void *data, int size) {
                static_cast<std::ostream *>(context)->write(static_cast<const char *>(data), size);
            };
            if (stbi_write_png_to_func(writeToStream, &out, static_cast<int>(outWidth), static_cast<int>(outHeight),
                                       3, rgb.data(), static_cast<int>(outWidth * 3)) == 0) {
                out.setstate(std::ios::failbit);
            }
        });
    }

    bool CreateWindowAndRenderer() {
        // The upscaling filter is a fragment shader, and SDL_Renderer cannot run custom
        // shaders - so a filter means presenting through GL ourselves. Only that case
        // pays for the GL path; with the filter off we keep the plain renderer, and a
        // failure to set GL up falls back to it too.
        // The filter is meant for native-resolution pixel art, so it's skipped when the GPU renderer already
        // renders at a higher internal resolution.
        const bool wantGL = m_config.upscaleFilter != kUpscaleFilterOff && m_config.resolutionScale <= 1;

        SDL_WindowFlags flags = SDL_WINDOW_FULLSCREEN | SDL_WINDOW_RESIZABLE | SDL_WINDOW_HIGH_PIXEL_DENSITY;
        if (wantGL) {
            SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_ES);
            SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, 3);
            SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, 1);
            flags |= SDL_WINDOW_OPENGL;
        }

        m_window = SDL_CreateWindow("NEON SATURN", 1280, 720, flags);
        if (m_window == nullptr) {
            SDL_Log("SDL_CreateWindow failed: %s", SDL_GetError());
            return false;
        }

        if (wantGL) {
            if (InitGLPresenter()) {
                return true;
            }
            SDL_LogWarn(SDL_LOG_CATEGORY_RENDER, "Upscaling filter unavailable; using the plain renderer");
            ShutdownGLPresenter();
        }

        if (!CreateRenderer("opengles2") && !CreateRenderer(nullptr)) {
            SDL_Log("SDL_CreateRenderer failed: %s", SDL_GetError());
            return false;
        }

        return EnsureTexture(m_frameWidth, m_frameHeight);
    }

    // ---- GL presenter (upscaling filter path) ----------------------------------

    static GLuint CompileShader(GLenum type, const char *source) {
        const GLuint shader = glCreateShader(type);
        if (shader == 0) {
            return 0;
        }
        glShaderSource(shader, 1, &source, nullptr);
        glCompileShader(shader);

        GLint compiled = GL_FALSE;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
        if (compiled != GL_TRUE) {
            GLint length = 0;
            glGetShaderiv(shader, GL_INFO_LOG_LENGTH, &length);
            std::string log(static_cast<std::size_t>(std::max(length, 1)), '\0');
            glGetShaderInfoLog(shader, length, nullptr, log.data());
            SDL_LogWarn(SDL_LOG_CATEGORY_RENDER, "Shader compile failed: %s", log.c_str());
            glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    bool BuildGLProgram() {
        const GLuint vertex = CompileShader(GL_VERTEX_SHADER, shaders::kXbrz6xVertex);
        if (vertex == 0) {
            return false;
        }
        const GLuint fragment = CompileShader(GL_FRAGMENT_SHADER, shaders::kXbrz6xFragment);
        if (fragment == 0) {
            glDeleteShader(vertex);
            return false;
        }

        m_glProgram = glCreateProgram();
        glAttachShader(m_glProgram, vertex);
        glAttachShader(m_glProgram, fragment);
        glLinkProgram(m_glProgram);
        glDeleteShader(vertex);
        glDeleteShader(fragment);

        GLint linked = GL_FALSE;
        glGetProgramiv(m_glProgram, GL_LINK_STATUS, &linked);
        if (linked != GL_TRUE) {
            GLint length = 0;
            glGetProgramiv(m_glProgram, GL_INFO_LOG_LENGTH, &length);
            std::string log(static_cast<std::size_t>(std::max(length, 1)), '\0');
            glGetProgramInfoLog(m_glProgram, length, nullptr, log.data());
            SDL_LogWarn(SDL_LOG_CATEGORY_RENDER, "Shader link failed: %s", log.c_str());
            glDeleteProgram(m_glProgram);
            m_glProgram = 0;
            return false;
        }

        m_uniTexture = glGetUniformLocation(m_glProgram, "Texture");
        m_uniDrawingSize = glGetUniformLocation(m_glProgram, "DrawingSize");
        m_uniTextureSize = glGetUniformLocation(m_glProgram, "TextureSize");
        return true;
    }

    void BuildGLQuad() {
        // Clip-space position + texture coordinate, as a triangle strip.
        // Row 0 of the framebuffer is the top of the image, so v is flipped here.
        static constexpr GLfloat kVertices[] = {
            -1.0f, -1.0f, 0.0f, 1.0f, //
            1.0f,  -1.0f, 1.0f, 1.0f, //
            -1.0f, 1.0f,  0.0f, 0.0f, //
            1.0f,  1.0f,  1.0f, 0.0f, //
        };

        glGenVertexArrays(1, &m_glVao);
        glBindVertexArray(m_glVao);
        glGenBuffers(1, &m_glVbo);
        glBindBuffer(GL_ARRAY_BUFFER, m_glVbo);
        glBufferData(GL_ARRAY_BUFFER, sizeof(kVertices), kVertices, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), nullptr);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(
            1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(GLfloat), reinterpret_cast<const void *>(2 * sizeof(GLfloat)));
        glBindVertexArray(0);
    }

    bool InitGLPresenter() {
        m_glContext = SDL_GL_CreateContext(m_window);
        if (m_glContext == nullptr) {
            SDL_LogWarn(SDL_LOG_CATEGORY_RENDER, "SDL_GL_CreateContext failed: %s", SDL_GetError());
            return false;
        }
        if (!SDL_GL_MakeCurrent(m_window, m_glContext)) {
            SDL_LogWarn(SDL_LOG_CATEGORY_RENDER, "SDL_GL_MakeCurrent failed: %s", SDL_GetError());
            return false;
        }
        SDL_GL_SetSwapInterval(1);

        if (!BuildGLProgram()) {
            return false;
        }
        BuildGLQuad();
        SDL_Log("Upscaling filter active: 6x xBRZ");
        return true;
    }

    void EnsureGLTexture(std::uint32_t width, std::uint32_t height) {
        if (m_glTexture != 0 && m_glTexWidth == width && m_glTexHeight == height) {
            return;
        }
        if (m_glTexture != 0) {
            glDeleteTextures(1, &m_glTexture);
            m_glTexture = 0;
        }

        glGenTextures(1, &m_glTexture);
        glBindTexture(GL_TEXTURE_2D, m_glTexture);
        // The shader reads via texelFetch, so filtering never applies; clamp is only for safety.
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        glTexImage2D(
            GL_TEXTURE_2D, 0, GL_RGBA8, static_cast<GLsizei>(width), static_cast<GLsizei>(height), 0, GL_RGBA,
            GL_UNSIGNED_BYTE, nullptr);
        m_glTexWidth = width;
        m_glTexHeight = height;
    }

    void PresentGL() {
        int outW = 0;
        int outH = 0;
        SDL_GetWindowSizeInPixels(m_window, &outW, &outH);
        if (outW <= 0 || outH <= 0) {
            return;
        }

        glViewport(0, 0, outW, outH);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);

        if (m_framePixels != nullptr && m_frameWidth > 0 && m_frameHeight > 0) {
            EnsureGLTexture(m_frameWidth, m_frameHeight);
            if (m_frameDirty) {
                glBindTexture(GL_TEXTURE_2D, m_glTexture);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
                glTexSubImage2D(
                    GL_TEXTURE_2D, 0, 0, 0, static_cast<GLsizei>(m_frameWidth), static_cast<GLsizei>(m_frameHeight),
                    GL_RGBA, GL_UNSIGNED_BYTE, m_framePixels);
                m_frameDirty = false;
            }
        }

        if (m_glTexture != 0) {
            const SDL_FRect dest = ComputeDestRect(static_cast<float>(outW), static_cast<float>(outH));
            // GL's viewport origin is bottom-left, so flip the destination's y.
            glViewport(
                static_cast<GLint>(dest.x), static_cast<GLint>(static_cast<float>(outH) - dest.y - dest.h),
                static_cast<GLsizei>(dest.w), static_cast<GLsizei>(dest.h));

            glUseProgram(m_glProgram);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, m_glTexture);
            if (m_uniTexture >= 0) {
                glUniform1i(m_uniTexture, 0);
            }
            if (m_uniDrawingSize >= 0) {
                glUniform2f(m_uniDrawingSize, static_cast<GLfloat>(m_frameWidth), static_cast<GLfloat>(m_frameHeight));
            }
            if (m_uniTextureSize >= 0) {
                glUniform2f(m_uniTextureSize, static_cast<GLfloat>(m_glTexWidth), static_cast<GLfloat>(m_glTexHeight));
            }
            glBindVertexArray(m_glVao);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            glBindVertexArray(0);
        }

        SDL_GL_SwapWindow(m_window);
    }

    void ShutdownGLPresenter() {
        if (m_glContext == nullptr) {
            return;
        }
        if (m_glVbo != 0) {
            glDeleteBuffers(1, &m_glVbo);
            m_glVbo = 0;
        }
        if (m_glVao != 0) {
            glDeleteVertexArrays(1, &m_glVao);
            m_glVao = 0;
        }
        if (m_glTexture != 0) {
            glDeleteTextures(1, &m_glTexture);
            m_glTexture = 0;
        }
        if (m_glProgram != 0) {
            glDeleteProgram(m_glProgram);
            m_glProgram = 0;
        }
        m_glTexWidth = 0;
        m_glTexHeight = 0;
        SDL_GL_DestroyContext(m_glContext);
        m_glContext = nullptr;
    }

    /// Android can drop the GL objects when the app is backgrounded; rebuild them
    /// rather than presenting to a dead program for the rest of the session.
    void RestoreGLPresenterIfLost() {
        if (m_glContext == nullptr || glIsProgram(m_glProgram) == GL_TRUE) {
            return;
        }
        SDL_LogWarn(SDL_LOG_CATEGORY_RENDER, "GL objects were lost; rebuilding the upscaling filter");
        m_glProgram = 0;
        m_glVao = 0;
        m_glVbo = 0;
        m_glTexture = 0;
        m_glTexWidth = 0;
        m_glTexHeight = 0;
        if (BuildGLProgram()) {
            BuildGLQuad();
            m_frameDirty = true;
        }
    }

    bool CreateRenderer(const char *rendererName) {
        if (m_renderer != nullptr) {
            SDL_DestroyRenderer(m_renderer);
            m_renderer = nullptr;
        }

        SDL_PropertiesID rendererProps = SDL_CreateProperties();
        if (rendererProps == 0) {
            SDL_Log("SDL_CreateProperties failed: %s", SDL_GetError());
            return false;
        }

        SDL_SetPointerProperty(rendererProps, SDL_PROP_RENDERER_CREATE_WINDOW_POINTER, m_window);
        SDL_SetNumberProperty(rendererProps, SDL_PROP_RENDERER_CREATE_PRESENT_VSYNC_NUMBER, 1);
        if (rendererName != nullptr) {
            SDL_SetStringProperty(rendererProps, SDL_PROP_RENDERER_CREATE_NAME_STRING, rendererName);
        }

        m_renderer = SDL_CreateRendererWithProperties(rendererProps);
        SDL_DestroyProperties(rendererProps);
        return m_renderer != nullptr;
    }

    bool InitializeAudio() {
        if (!m_audioSystem.Init(kAudioSampleRate, kAudioFormat, kAudioChannels, kAudioBufferFrames)) {
            SDL_Log("Audio init failed: %s", SDL_GetError());
            return false;
        }

        if (!m_audioSystem.Start()) {
            SDL_Log("Audio start failed: %s", SDL_GetError());
            return false;
        }

        m_audioStarted = true;
        return true;
    }

    bool InitializeCore() {
        if (m_config.iplPath.empty() || m_config.discPath.empty()) {
            SDL_Log("Bootstrap config is incomplete");
            return false;
        }

        std::error_code error{};
        std::filesystem::create_directories(StateDirectory(), error);
        if (error) {
            SDL_Log("Failed to create state directory: %s", error.message().c_str());
            return false;
        }

        std::filesystem::create_directories(SavesDirectory(), error);
        if (error) {
            SDL_Log("Failed to create saves directory: %s", error.message().c_str());
            return false;
        }

        m_saturn.configuration.cdblock.useLLE = !m_config.cdbPath.empty();
        m_saturn.configuration.NotifyObservers();

        if (!ActivateRenderer()) {
            return false;
        }

        m_saturn.VDP.SetEnhancements({
            .deinterlace = m_config.deinterlace,
            .transparentMeshes = m_config.transparentMeshes,
        });

        // Resolution changes are delivered alongside each completed frame
        m_saturn.VDP.SetSoftwareRenderCallback(
            util::MakeClassMemberOptionalCallback<&EmulatorApp::OnFrameComplete>(this));
        m_saturn.VDP.SetVulkanFrameReadyCallback(
            util::MakeClassMemberOptionalCallback<&EmulatorApp::OnVulkanFrameReady>(this));

        m_saturn.SCSP.SetSampleCallback(
            util::MakeClassMemberOptionalCallback<&app::AudioSystem::ReceiveSample>(&m_audioSystem));

        m_saturn.SMPC.GetPeripheralPort1().SetPeripheralReportCallback(
            util::MakeClassMemberOptionalCallback<&EmulatorApp::OnPeripheralReport>(this));
        ConnectPort1Pad();

        const auto iplLoadResult = util::LoadIPLROM(m_config.iplPath, m_saturn);
        if (!iplLoadResult.succeeded) {
            SDL_Log("IPL load failed: %s", iplLoadResult.errorMessage.c_str());
            return false;
        }

        if (!m_config.cdbPath.empty()) {
            const auto cdbLoadResult = util::LoadCDBlockROM(m_config.cdbPath, m_saturn);
            if (!cdbLoadResult.succeeded) {
                SDL_Log("CD Block ROM load failed: %s", cdbLoadResult.errorMessage.c_str());
                return false;
            }
        }

        error.clear();
        ymir::smpc::PersistentSMPCData smpcData{};
        if (LoadPersistentSMPCData(StateDirectory() / "smpc.bin", smpcData, error)) {
            m_saturn.SMPC.LoadPersistentData(smpcData);
        } else if (error && error.value() != ENOENT) {
            SDL_Log("SMPC persistent load warning: %s", error.message().c_str());
        }

        // Persist SMPC settings the moment they change. Android kills processes without
        // running Shutdown(), so saving only on exit loses BIOS settings and clock changes.
        // Fires from the emulator thread on SETSMEM/SETTIME only, so a direct write is fine.
        if (!m_config.dataRoot.empty()) {
            m_saturn.SMPC.SetPersistDataCallback(
                {this, [](const ymir::smpc::PersistentSMPCData &data, void *ctx) {
                     static_cast<EmulatorApp *>(ctx)->WritePersistentSMPCData(data);
                 }});
        }

        ymir::media::Disc disc{};
        const bool discLoaded = ymir::media::LoadDisc(
            m_config.discPath, disc, false,
            [](ymir::media::MessageType type, std::string message) {
                switch (type) {
                case ymir::media::MessageType::Error:
                case ymir::media::MessageType::NotValid: SDL_Log("Disc load: %s", message.c_str()); break;
                default: SDL_LogVerbose(SDL_LOG_CATEGORY_APPLICATION, "Disc load: %s", message.c_str()); break;
                }
            });
        if (!discLoaded) {
            SDL_Log("Disc load failed for %s", m_config.discPath.c_str());
            return false;
        }

        const std::string cheevosHash = cheevos::HashDisc(disc);

        {
            std::scoped_lock lock{m_coreMutex};
            // Sets the SMPC area code from the disc header
            m_saturn.LoadDisc(std::move(disc));
            UseIPLForRegion();
            InsertExpansionCartridge();
            if (!LoadPerGameInternalBackupMemory()) {
                return false;
            }
            m_coreInitialized = true;
        }

        if (!m_config.cheevosUser.empty() && !m_config.cheevosToken.empty()) {
            if (cheevosHash.empty()) {
                SDL_Log("RetroAchievements: no Saturn header on the disc, achievements stay off");
            }
            cheevos::BeginSession(m_saturn.mem, cheevosHash, m_config.cheevosUser, m_config.cheevosToken);
        }

        if (m_config.rewindEnabled) {
            // Rewind snapshots leave the GPU renderer's VDP1 framebuffers to be filled in on the rewind thread, so
            // taking one does not stall the emulator until the GPU has finished the frame.
            m_rewindBuffer.PrepareState = [this](ymir::savestate::SaveState &state) {
                m_saturn.FinishDeferredSaveState(state);
            };
            m_rewindBuffer.Start();
        }
        return true;
    }

    // Each game gets its own 32 KiB internal backup memory, as desktop Ymir does with its per-game option. One shared
    // image ran out of room: Shining Force III needs about half of it, so a couple of other games' saves left it unable
    // to save at all. Needs the disc header, so it runs after LoadDisc and before the first frame.
    bool LoadPerGameInternalBackupMemory() {
        const std::filesystem::path dir = SavesDirectory() / "games";
        std::error_code error{};
        std::filesystem::create_directories(dir, error);
        if (error) {
            SDL_Log("Failed to create per-game saves directory: %s", error.message().c_str());
            return false;
        }

        const std::filesystem::path path = dir / (GameFileName() + ".bkr");
        const bool isNew = !std::filesystem::is_regular_file(path, error);
        error.clear();
        m_saturn.LoadInternalBackupMemoryImage(path, false, error);
        if (error) {
            SDL_Log("Internal backup RAM setup failed: %s", error.message().c_str());
            return false;
        }
        if (isNew) {
            SeedFromSharedBackupMemory();
        }
        SDL_Log("Internal backup RAM: %s", path.filename().c_str());
        return true;
    }

    // Brings saves over from the old shared image the first time a game gets its own memory. They are copied only while
    // at least half the memory stays free, so a nearly full shared image cannot leave a game without room for a big
    // save. The shared image is opened copy-on-write and never changed.
    void SeedFromSharedBackupMemory() {
        const std::filesystem::path sharedPath = SavesDirectory() / "internal.bkr";
        if (!std::filesystem::is_regular_file(sharedPath)) {
            return;
        }
        std::error_code error{};
        ymir::bup::BackupMemory shared{};
        if (shared.LoadFrom(sharedPath, true, error) != ymir::bup::BackupMemoryImageLoadResult::Success ||
            !shared.IsHeaderValid()) {
            SDL_Log("Old shared backup RAM could not be read; starting this game with empty memory");
            return;
        }
        if (shared.List().empty()) {
            return;
        }
        const uint32_t used = shared.GetUsedBlocks();
        const uint32_t total = shared.GetTotalBlocks();
        if (used * 2 > total) {
            SDL_Log("Old shared backup RAM is %u/%u blocks full; starting this game with empty memory", used, total);
            return;
        }
        auto &internal = m_saturn.mem.GetInternalBackupRAM();
        if (internal.CopyFrom(shared)) {
            SDL_Log("Copied old shared backup RAM saves (%u/%u blocks) into this game's memory", used, total);
        }
    }

    // "<title> [<serial>]", the same naming desktop Ymir uses for its per-game backup memory files, so they can be
    // moved between the two. Falls back to the disc image's file name when the header has no serial.
    std::string GameFileName() const {
        const auto sanitize = [](std::string text) {
            for (char &ch : text) {
                if (ch == ':' || ch == '|' || ch == '<' || ch == '>' || ch == '/' || ch == '\\' || ch == '*' ||
                    ch == '?' || ch == '"' || static_cast<unsigned char>(ch) < 0x20 || (ch & 0x80)) {
                    ch = '_';
                }
            }
            const auto first = text.find_first_not_of(' ');
            const auto last = text.find_last_not_of(' ');
            text = first == std::string::npos ? std::string{} : text.substr(first, last - first + 1);
            if (text.size() > 96) {
                text.resize(96);
            }
            return text;
        };

        const auto &header = m_saturn.GetCDInterface().GetDiscHeader();
        const std::string serial = sanitize(header.productNumber);
        if (!serial.empty()) {
            const std::string title = sanitize(header.gameTitle);
            return title.empty() ? "[" + serial + "]" : title + " [" + serial + "]";
        }
        std::string stem = sanitize(std::filesystem::path{m_config.discPath}.stem().string());
        return stem.empty() ? std::string{"nodisc"} : stem;
    }

    // Fills the cartridge slot from the setting. "auto" follows the game database, which is what the SNK fighters
    // (KOF '96/'97, Real Bout, Samurai Spirits, Metal Slug...) need: they refuse to boot without the 1 MiB RAM cart.
    // Must run before the first frame; save states carry the cart type and contents, so loading one swaps it as needed.
    void InsertExpansionCartridge() {
        using Cart = ymir::db::Cartridge;
        Cart cart = Cart::None;
        const std::string &setting = m_config.cartridge;
        if (setting == "dram8") {
            cart = Cart::DRAM8Mbit;
        } else if (setting == "dram32") {
            cart = Cart::DRAM32Mbit;
        } else if (setting != "none") {
            const auto &header = m_saturn.GetCDInterface().GetDiscHeader();
            if (const auto *info = ymir::db::GetGameInfo(header.productNumber, m_saturn.GetDiscHash())) {
                cart = info->GetCartridge();
            }
        }

        switch (cart) {
        case Cart::DRAM8Mbit: m_saturn.InsertCartridge<ymir::cart::DRAM8MbitCartridge>(); break;
        case Cart::DRAM32Mbit: m_saturn.InsertCartridge<ymir::cart::DRAM32MbitCartridge>(); break;
        case Cart::DRAM48Mbit: m_saturn.InsertCartridge<ymir::cart::DRAM48MbitCartridge>(); break;
        case Cart::ROM_KOF95:
        case Cart::ROM_Ultraman:
            // These need a dump of the game's ROM cart, which the app has no way to import yet.
            SDL_Log("Game needs a ROM cartridge, which is not supported; leaving the slot empty");
            m_saturn.RemoveCartridge();
            return;
        case Cart::BackupRAM:
            // Only extra save space; the internal backup RAM is enough to play.
        case Cart::None: m_saturn.RemoveCartridge(); return;
        }
        SDL_Log("Expansion cartridge (%s): %s", setting.c_str(),
                cart == Cart::DRAM8Mbit    ? "8 Mbit DRAM"
                : cart == Cart::DRAM32Mbit ? "32 Mbit DRAM"
                                           : "48 Mbit DRAM");
    }

    void ConnectPort1Pad() {
        auto &port = m_saturn.SMPC.GetPeripheralPort1();
        if (m_config.analogPad) {
            port.ConnectAnalogPad();
        } else {
            port.ConnectControlPad();
        }
        SDL_Log("Port 1: %s", m_config.analogPad ? "3D Control Pad" : "Control Pad");
    }

    // Swaps in the imported IPL ROM made for the disc's region, if one is better than the one loaded.
    void UseIPLForRegion() {
        if (m_config.iplDir.empty()) {
            return;
        }
        const auto candidates = ScanIPLDirectory(m_config.iplDir);
        const uint8_t areaCode = m_saturn.SMPC.GetAreaCode();
        const auto *chosen = SelectIPL(candidates, areaCode);
        if (chosen == nullptr) {
            SDL_Log("No known IPL ROM for area code %X; keeping %s", areaCode, m_config.iplPath.c_str());
            return;
        }
        if (chosen->path == std::filesystem::path{m_config.iplPath}) {
            return;
        }
        if (const auto result = util::LoadIPLROM(chosen->path, m_saturn); !result.succeeded) {
            SDL_Log("IPL load failed for %s: %s", chosen->path.c_str(), result.errorMessage.c_str());
            return;
        }
        SDL_Log("Using IPL ROM %s (%s) for area code %X", chosen->path.c_str(), chosen->info->version, areaCode);
        m_config.iplPath = chosen->path.string();
        m_saturn.Reset(true);
    }

    // Mirrors the desktop frontend's rewind stepping. On a successful pop the restored
    // state is still run for a frame: that is what renders it and advances audio, so each
    // iteration ends up displaying one frame earlier than the last.
    void StepEmulatedFrame() {
        const bool rewindRunning = m_rewindBuffer.IsRunning();
        const bool rewinding = rewindRunning && m_rewindRequested.load();

        bool runFrame = true;
        if (rewinding) {
            if (m_rewindBuffer.PopState()) {
                if (!m_saturn.LoadState(m_rewindBuffer.NextState)) {
                    runFrame = false;
                }
            } else {
                // Reached the start of the buffer - hold on the oldest frame.
                runFrame = false;
            }
        }

        if (runFrame) [[likely]] {
            m_saturn.RunFrame();
            // Walking back through rewind replays the past; only forward play earns achievements.
            if (!rewinding) {
                cheevos::OnFrame();
            }
        }

        // Capture only while running forwards, otherwise rewinding would immediately
        // overwrite the timeline it is walking back through.
        if (rewindRunning && !rewinding) {
            // The previous snapshot may still be waiting for the GPU on the rewind thread
            m_rewindBuffer.WaitForProcessing();
            m_saturn.SaveState(m_rewindBuffer.NextState, true);
            m_rewindBuffer.ProcessState();
        }
    }

    void HandleEvent(const SDL_Event &event) {
        switch (event.type) {
        case SDL_EVENT_QUIT:
            m_running = false;
            break;

        case SDL_EVENT_RENDER_DEVICE_RESET:
            DestroyTexture();
            EnsureTexture(m_frameWidth, m_frameHeight);
            break;

        case SDL_EVENT_WILL_ENTER_BACKGROUND:
            if (m_audioStarted && m_audioSystem.IsRunning()) {
                m_audioSystem.Stop();
            }
            break;

        case SDL_EVENT_DID_ENTER_FOREGROUND:
            if (!m_paused.load() && m_audioStarted && !m_audioSystem.IsRunning()) {
                m_audioSystem.Start();
            }
            RestoreGLPresenterIfLost();
            break;

        case SDL_EVENT_KEY_DOWN:
        case SDL_EVENT_KEY_UP:
            if (!m_paused.load()) {
                HandleKeyboard(event.key.scancode, event.key.down);
            }
            break;

        default:
            break;
        }
    }

    void HandleKeyboard(SDL_Scancode scancode, bool pressed) {
        std::scoped_lock lock{m_inputMutex};
        switch (scancode) {
        case SDL_SCANCODE_UP: m_physicalDpadUp = pressed; RebuildPhysicalDirections(); break;
        case SDL_SCANCODE_DOWN: m_physicalDpadDown = pressed; RebuildPhysicalDirections(); break;
        case SDL_SCANCODE_LEFT: m_physicalDpadLeft = pressed; RebuildPhysicalDirections(); break;
        case SDL_SCANCODE_RIGHT: m_physicalDpadRight = pressed; RebuildPhysicalDirections(); break;
        case SDL_SCANCODE_RETURN: SetButtonState(m_physicalButtons, Button::Start, pressed); break;
        case SDL_SCANCODE_Z: SetButtonState(m_physicalButtons, Button::A, pressed); break;
        case SDL_SCANCODE_X: SetButtonState(m_physicalButtons, Button::B, pressed); break;
        case SDL_SCANCODE_C: SetButtonState(m_physicalButtons, Button::C, pressed); break;
        case SDL_SCANCODE_A: SetButtonState(m_physicalButtons, Button::X, pressed); break;
        case SDL_SCANCODE_S: SetButtonState(m_physicalButtons, Button::Y, pressed); break;
        case SDL_SCANCODE_D: SetButtonState(m_physicalButtons, Button::Z, pressed); break;
        case SDL_SCANCODE_Q: SetButtonState(m_physicalButtons, Button::L, pressed); break;
        case SDL_SCANCODE_W: SetButtonState(m_physicalButtons, Button::R, pressed); break;
        default:
            break;
        }
    }

    void ResetInputs() {
        std::scoped_lock lock{m_inputMutex};
        m_physicalButtons = Button::Default;
        m_touchButtons = Button::Default;
        m_padButtons = Button::Default;
        m_physicalDpadUp = false;
        m_physicalDpadDown = false;
        m_physicalDpadLeft = false;
        m_physicalDpadRight = false;
        m_padStickX = 0.0f;
        m_padStickY = 0.0f;
        m_touchDpadX = 0;
        m_touchDpadY = 0;
        m_touchAnalogX = 0.0f;
        m_touchAnalogY = 0.0f;
    }

    void RebuildPhysicalDirections() {
        SetButtonState(m_physicalButtons, Button::Up, m_physicalDpadUp);
        SetButtonState(m_physicalButtons, Button::Down, m_physicalDpadDown);
        SetButtonState(m_physicalButtons, Button::Left, m_physicalDpadLeft);
        SetButtonState(m_physicalButtons, Button::Right, m_physicalDpadRight);
    }

    void RebuildTouchDirections() {
        static constexpr float kDirectionThreshold = 0.45f;
        SetButtonState(m_touchButtons, Button::Up, m_touchDpadY < 0 || m_touchAnalogY <= -kDirectionThreshold);
        SetButtonState(m_touchButtons, Button::Down, m_touchDpadY > 0 || m_touchAnalogY >= kDirectionThreshold);
        SetButtonState(m_touchButtons, Button::Left, m_touchDpadX < 0 || m_touchAnalogX <= -kDirectionThreshold);
        SetButtonState(m_touchButtons, Button::Right, m_touchDpadX > 0 || m_touchAnalogX >= kDirectionThreshold);
    }

    void SetButtonState(Button &buttonMask, Button button, bool pressed) {
        if (pressed) {
            buttonMask &= ~button;
        } else {
            buttonMask |= button;
        }
    }

    /// Activates the configured renderer. The Vulkan renderer is tried at the requested internal resolution first,
    /// then at lower resolutions (the larger ones need more GPU memory), and the software renderer is the fallback
    /// for devices that can't run it at all.
    bool ActivateRenderer() {
        // The finished frame becomes one SDL texture, up to 704 pixels wide per scale step (hi-res modes), so a
        // scale whose frames the presenter can't hold would only show a black screen.
        int maxScale = m_config.resolutionScale;
        if (m_renderer != nullptr) {
            const auto maxTexture = SDL_GetNumberProperty(SDL_GetRendererProperties(m_renderer),
                                                          SDL_PROP_RENDERER_MAX_TEXTURE_SIZE_NUMBER, 0);
            if (maxTexture > 0) {
                const int fits = static_cast<int>(maxTexture / ymir::vdp::kMaxResH);
                if (fits < maxScale) {
                    SDL_Log("Max texture size %d fits only %dx; capping internal resolution",
                            static_cast<int>(maxTexture), fits);
                    maxScale = std::max(fits, 1);
                }
            }
        }

        // Only the settings menu's steps: an odd one in between (7x, 5x) costs nearly as much memory as the one
        // that just failed.
        static constexpr std::array<int, 6> kScaleSteps{8, 6, 4, 3, 2, 1};
        for (const int scale : kScaleSteps) {
            if (scale > maxScale) {
                continue;
            }
            auto result = m_saturn.VDP.UseVulkanRenderer(static_cast<std::uint32_t>(scale));
            if (result && result.Value() != nullptr) {
                SDL_Log("Using Vulkan renderer on %s at %dx internal resolution",
                        result.Value()->GetDeviceName().c_str(), scale);
                m_activeResolutionScale = scale;
                return true;
            }
            SDL_Log("Vulkan renderer unavailable at %dx: %s", scale,
                    result.HasError() ? result.Error().message.c_str() : "unknown error");
        }

        m_activeResolutionScale = 0;
        if (auto result = m_saturn.VDP.UseSoftwareRenderer(); !result || result.Value() == nullptr) {
            SDL_Log("Failed to activate software renderer: %s",
                    result.HasError() ? result.Error().message.c_str() : "unknown error");
            return false;
        }
        SDL_Log("Using software renderer");
        return true;
    }

    void OnResolutionChanged(std::uint32_t width, std::uint32_t height) {
        if (width == 0 || height == 0) {
            return;
        }

        m_frameWidth = width;
        m_frameHeight = height;
        m_framebuffer.resize(static_cast<std::size_t>(width) * static_cast<std::size_t>(height));
    }

    void OnFrameComplete(std::uint32_t *framebuffer, std::uint32_t width, std::uint32_t height) {
        OnResolutionChanged(width, height);
        if (m_framebuffer.empty()) {
            return;
        }

        std::copy_n(
            framebuffer,
            static_cast<std::size_t>(width) * static_cast<std::size_t>(height),
            m_framebuffer.begin());
        m_framePixels = m_framebuffer.data();
        m_frameDirty = true;
    }

    void OnVulkanFrameReady(std::uint32_t *framebuffer, std::uint32_t width, std::uint32_t height) {
        if (width == 0 || height == 0) {
            return;
        }
        m_frameWidth = width;
        m_frameHeight = height;
        m_framePixels = framebuffer;
        m_frameDirty = true;
    }

    void OnPeripheralReport(ymir::peripheral::PeripheralReport &report) {
        std::scoped_lock lock{m_inputMutex};
        const Button combinedButtons = m_physicalButtons & m_touchButtons & m_padButtons;

        if (report.type == ymir::peripheral::PeripheralType::AnalogPad) {
            const float analogX = StrongerAnalogValue(m_padStickX, m_touchAnalogX);
            const float analogY = StrongerAnalogValue(m_padStickY, m_touchAnalogY);

            report.report.analogPad.buttons = combinedButtons;
            report.report.analogPad.analog = (std::abs(analogX) > 0.01f || std::abs(analogY) > 0.01f);
            report.report.analogPad.x = FloatToAnalogAxis(analogX);
            report.report.analogPad.y = FloatToAnalogAxis(analogY);
            report.report.analogPad.l = IsButtonPressed(combinedButtons, Button::L) ? 0xFF : 0x00;
            report.report.analogPad.r = IsButtonPressed(combinedButtons, Button::R) ? 0xFF : 0x00;
        } else if (report.type == ymir::peripheral::PeripheralType::ControlPad) {
            report.report.controlPad.buttons = combinedButtons;
        }
    }

    bool EnsureTexture(std::uint32_t width, std::uint32_t height) {
        if (m_renderer == nullptr || width == 0 || height == 0) {
            return false;
        }

        if (m_texture != nullptr && m_textureWidth == width && m_textureHeight == height) {
            return true;
        }

        DestroyTexture();
        m_texture = SDL_CreateTexture(
            m_renderer, SDL_PIXELFORMAT_XBGR8888, SDL_TEXTUREACCESS_STREAMING, static_cast<int>(width),
            static_cast<int>(height));
        if (m_texture == nullptr) {
            SDL_Log("SDL_CreateTexture failed: %s", SDL_GetError());
            return false;
        }

        SDL_SetTextureScaleMode(m_texture,
            m_config.textureFilter == "bilinear" ? SDL_SCALEMODE_LINEAR : SDL_SCALEMODE_NEAREST);
        m_textureWidth = width;
        m_textureHeight = height;
        return true;
    }

    /// Letterboxes the frame to the configured aspect ratio inside the output surface.
    /// Shared by both presenters so they stay pixel-identical.
    SDL_FRect ComputeDestRect(float outW, float outH) const {
        if (m_config.aspectRatio == "stretch") {
            return {.x = 0.0f, .y = 0.0f, .w = outW, .h = outH};
        }

        const float targetAspect = m_config.aspectRatio == "16:9" ? 16.0f / 9.0f : 4.0f / 3.0f;
        const float windowAspect = outW / outH;

        SDL_FRect dest{};
        if (windowAspect > targetAspect) {
            dest.h = outH;
            dest.w = dest.h * targetAspect;
            dest.x = (outW - dest.w) / 2.0f;
            dest.y = 0.0f;
        } else {
            dest.w = outW;
            dest.h = dest.w / targetAspect;
            dest.x = 0.0f;
            dest.y = (outH - dest.h) / 2.0f;

            // Keep the image clear of the touch controls: right under the top row, or right above the lower controls
            // when it does not fit between them. TouchControlsView.placeGameInBand draws the editor guide the same way.
            const float bandTop = g_gameBandTop.load(std::memory_order_relaxed);
            const float bandBottom = g_gameBandBottom.load(std::memory_order_relaxed);
            if (bandTop >= 0.0f && bandBottom > bandTop) {
                const float top = bandTop * outH;
                const float bottom = bandBottom * outH;
                dest.y = top + dest.h <= bottom ? top : bottom - dest.h;
                dest.y = std::clamp(dest.y, 0.0f, std::max(outH - dest.h, 0.0f));
            }
        }
        return dest;
    }

    void Present() {
        if (m_glContext != nullptr) {
            PresentGL();
            return;
        }

        if (!EnsureTexture(m_frameWidth, m_frameHeight)) {
            m_running = false;
            return;
        }

        if (m_frameDirty && m_framePixels != nullptr) {
            SDL_UpdateTexture(
                m_texture, nullptr, m_framePixels, static_cast<int>(m_frameWidth * sizeof(std::uint32_t)));
            m_frameDirty = false;
        }

        SDL_SetRenderDrawColor(m_renderer, 0, 0, 0, 255);
        SDL_RenderClear(m_renderer);
        if (m_texture != nullptr) {
            int outW = 0;
            int outH = 0;
            SDL_GetRenderOutputSize(m_renderer, &outW, &outH);
            if (outW > 0 && outH > 0) {
                const SDL_FRect dest = ComputeDestRect(static_cast<float>(outW), static_cast<float>(outH));
                SDL_RenderTexture(m_renderer, m_texture, nullptr, &dest);
            }
        }
        SDL_RenderPresent(m_renderer);
    }

    void DestroyTexture() {
        if (m_texture != nullptr) {
            SDL_DestroyTexture(m_texture);
            m_texture = nullptr;
        }
        m_textureWidth = 0;
        m_textureHeight = 0;
    }

    void Shutdown() {
        SetActiveApp(nullptr);
        m_rewindBuffer.Stop();
        cheevos::EndSession();

        // Drop the callback first so ~SMPC() cannot call back into a half-torn-down app
        m_saturn.SMPC.ClearPersistDataCallback();
        if (!m_config.dataRoot.empty()) {
            ymir::smpc::PersistentSMPCData smpcData{};
            m_saturn.SMPC.SavePersistentData(smpcData);
            WritePersistentSMPCData(smpcData);
        }

        if (m_audioStarted && m_audioSystem.IsRunning()) {
            m_audioSystem.Stop();
        }
        m_audioSystem.Deinit();

        DestroyTexture();
        ShutdownGLPresenter();
        if (m_renderer != nullptr) {
            SDL_DestroyRenderer(m_renderer);
            m_renderer = nullptr;
        }
        if (m_window != nullptr) {
            SDL_DestroyWindow(m_window);
            m_window = nullptr;
        }

        SDL_Quit();
    }
};

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeSetPaused(JNIEnv *, jobject, jboolean paused) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        app->SetPaused(paused == JNI_TRUE);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeSaveState(JNIEnv *env, jobject, jint slotIndex) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        return env->NewStringUTF(app->SaveStateToSlot(static_cast<std::size_t>(slotIndex)).message.c_str());
    }

    return env->NewStringUTF("Emulator is not ready yet");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeLoadState(JNIEnv *env, jobject, jint slotIndex) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        return env->NewStringUTF(app->LoadStateFromSlot(static_cast<std::size_t>(slotIndex)).message.c_str());
    }

    return env->NewStringUTF("Emulator is not ready yet");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeGetSaveStatesDirectory(JNIEnv *env, jobject) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        return env->NewStringUTF(app->CurrentSaveStatesDirectory().c_str());
    }
    return env->NewStringUTF("");
}

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeExitEmulator(JNIEnv *, jobject) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        app->RequestStop();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeSetRewind(JNIEnv *, jobject, jboolean rewind) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        app->SetRewind(rewind == JNI_TRUE);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeSetAnalogPad(JNIEnv *, jobject, jboolean analog) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        app->SetAnalogPad(analog == JNI_TRUE);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeSetGameBand(JNIEnv *, jobject, jfloat top, jfloat bottom) {
    g_gameBandTop.store(top, std::memory_order_relaxed);
    g_gameBandBottom.store(bottom, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeUpdateTouchControls(
    JNIEnv *,
    jobject,
    jint buttonMask,
    jint dpadX,
    jint dpadY,
    jfloat analogX,
    jfloat analogY) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        app->SetTouchControls(
            static_cast<std::uint32_t>(buttonMask),
            static_cast<int>(dpadX),
            static_cast<int>(dpadY),
            static_cast<float>(analogX),
            static_cast<float>(analogY));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_izzy2lost_neonsaturn_EmulatorActivity_nativeUpdateGamepad(
    JNIEnv *, jobject, jint buttonMask, jfloat stickX, jfloat stickY) {
    if (auto *app = GetActiveApp(); app != nullptr) {
        app->SetGamepadState(
            static_cast<std::uint32_t>(buttonMask), static_cast<float>(stickX), static_cast<float>(stickY));
    }
}

} // namespace neonsaturn::android

int SDL_main(int argc, char **argv) {
    auto config = neonsaturn::android::BootstrapConfigFromArgs(argc, argv);
    SDL_Log(
        "Bootstrap args parsed: ipl=%s disc=%s cdb=%s controllerdb=%s dataRoot=%s",
        config.iplPath.empty() ? "missing" : "set",
        config.discPath.empty() ? "missing" : "set",
        config.cdbPath.empty() ? "missing" : "unset",
        config.gameControllerDbPath.empty() ? "unset" : "set",
        config.dataRoot.empty() ? "missing" : "set");
    auto app = std::make_unique<neonsaturn::android::EmulatorApp>(std::move(config));
    return app->Run();
}
