#include "cluster_display.h"

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD

#include <Arduino.h>
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <esp_display_panel.hpp>
#include <esp_heap_caps.h>

namespace cluster_display {
namespace {

constexpr int kWidth = 800;
constexpr int kHeight = 480;
constexpr size_t kCanvasBytes = static_cast<size_t>(kWidth) * static_cast<size_t>(kHeight) * sizeof(uint16_t);

constexpr uint16_t kMaxSpeedKmh = 180U;
constexpr uint16_t kSpeedGreenMax = 60U;
constexpr uint16_t kSpeedNormalMax = 120U;
constexpr uint16_t kOverspeedKmh = 120U;

constexpr uint16_t kMaxRpm = 9500U;
constexpr uint16_t kRpmGreenMax = 3500U;
constexpr uint16_t kRpmNormalMax = 7500U;

constexpr float kBatteryDisplayMaxV = 12.6f;

// Set to true only if red and blue channels appear swapped on your specific RGB panel.
constexpr bool kSwapRedBlue = false;

constexpr uint16_t makeRgb565(uint8_t r, uint8_t g, uint8_t b) {
    if (kSwapRedBlue) {
        const uint8_t tmp = r;
        r = b;
        b = tmp;
    }
    return static_cast<uint16_t>(((r & 0xF8U) << 8) | ((g & 0xFCU) << 3) | (b >> 3));
}

// Identical slider/pointer color in both Light and Dark mode.
const uint16_t kSliderDarkYellow = makeRgb565(0xD9, 0x77, 0x06);
const uint16_t kMarkerOutlineDark = makeRgb565(0x11, 0x11, 0x11);

struct Palette {
    uint16_t bg;
    uint16_t card;
    uint16_t card_alt;
    uint16_t border;
    uint16_t text;
    uint16_t muted;
    uint16_t track;
    uint16_t grey_off;
    uint16_t green_col;
    uint16_t normal_zone;
    uint16_t red_col;
    uint16_t slider_col;
    uint16_t abs_amber;
    uint16_t hi_blue;
};

// Phone-style neutral Dark Mode
const Palette kDarkPalette = {
    makeRgb565(0x00, 0x00, 0x00),
    makeRgb565(0x14, 0x14, 0x16),
    makeRgb565(0x1C, 0x1C, 0x1E),
    makeRgb565(0x2C, 0x2C, 0x2E),
    makeRgb565(0xFF, 0xFF, 0xFF),
    makeRgb565(0x8E, 0x8E, 0x93),
    makeRgb565(0x2C, 0x2C, 0x2E),
    makeRgb565(0x6E, 0x6E, 0x73),
    makeRgb565(0x22, 0xC5, 0x5E),
    makeRgb565(0xE5, 0xE5, 0xEA),
    makeRgb565(0xEF, 0x44, 0x44),
    kSliderDarkYellow,
    makeRgb565(0xF5, 0x9E, 0x0B),
    makeRgb565(0x38, 0xBD, 0xF8),
};

// Phone-style neutral Light Mode
const Palette kLightPalette = {
    makeRgb565(0xF2, 0xF2, 0xF7),
    makeRgb565(0xFF, 0xFF, 0xFF),
    makeRgb565(0xE5, 0xE5, 0xEA),
    makeRgb565(0xC7, 0xC7, 0xCC),
    makeRgb565(0x11, 0x11, 0x11),
    makeRgb565(0x63, 0x63, 0x66),
    makeRgb565(0xE5, 0xE5, 0xEA),
    makeRgb565(0x8E, 0x8E, 0x93),
    makeRgb565(0x16, 0xA3, 0x4A),
    makeRgb565(0xD4, 0xD4, 0xD8),
    makeRgb565(0xDC, 0x26, 0x26),
    kSliderDarkYellow,
    makeRgb565(0xD9, 0x77, 0x06),
    makeRgb565(0x02, 0x84, 0xC7),
};

// Standard 5x7 ASCII font (0x20..0x7E), column-major 5 bytes per glyph, LSB = top row.
constexpr uint8_t kFont5x7[][5] = {
    {0x00, 0x00, 0x00, 0x00, 0x00}, // ' '
    {0x00, 0x00, 0x5F, 0x00, 0x00}, // '!'
    {0x00, 0x07, 0x00, 0x07, 0x00}, // '"'
    {0x14, 0x7F, 0x14, 0x7F, 0x14}, // '#'
    {0x24, 0x2A, 0x7F, 0x2A, 0x12}, // '$'
    {0x23, 0x13, 0x08, 0x64, 0x62}, // '%'
    {0x36, 0x49, 0x55, 0x22, 0x50}, // '&'
    {0x00, 0x05, 0x03, 0x00, 0x00}, // '''
    {0x00, 0x1C, 0x22, 0x41, 0x00}, // '('
    {0x00, 0x41, 0x22, 0x1C, 0x00}, // ')'
    {0x08, 0x2A, 0x1C, 0x2A, 0x08}, // '*'
    {0x08, 0x08, 0x3E, 0x08, 0x08}, // '+'
    {0x00, 0x50, 0x30, 0x00, 0x00}, // ','
    {0x08, 0x08, 0x08, 0x08, 0x08}, // '-'
    {0x00, 0x60, 0x60, 0x00, 0x00}, // '.'
    {0x20, 0x10, 0x08, 0x04, 0x02}, // '/'
    {0x3E, 0x51, 0x49, 0x45, 0x3E}, // '0'
    {0x00, 0x42, 0x7F, 0x40, 0x00}, // '1'
    {0x42, 0x61, 0x51, 0x49, 0x46}, // '2'
    {0x21, 0x41, 0x45, 0x4B, 0x31}, // '3'
    {0x18, 0x14, 0x12, 0x7F, 0x10}, // '4'
    {0x27, 0x45, 0x45, 0x45, 0x39}, // '5'
    {0x3C, 0x4A, 0x49, 0x49, 0x30}, // '6'
    {0x01, 0x71, 0x09, 0x05, 0x03}, // '7'
    {0x36, 0x49, 0x49, 0x49, 0x36}, // '8'
    {0x06, 0x49, 0x49, 0x29, 0x1E}, // '9'
    {0x00, 0x36, 0x36, 0x00, 0x00}, // ':'
    {0x00, 0x56, 0x36, 0x00, 0x00}, // ';'
    {0x00, 0x08, 0x14, 0x22, 0x41}, // '<'
    {0x14, 0x14, 0x14, 0x14, 0x14}, // '='
    {0x41, 0x22, 0x14, 0x08, 0x00}, // '>'
    {0x02, 0x01, 0x51, 0x09, 0x06}, // '?'
    {0x32, 0x49, 0x79, 0x41, 0x3E}, // '@'
    {0x7E, 0x11, 0x11, 0x11, 0x7E}, // 'A'
    {0x7F, 0x49, 0x49, 0x49, 0x36}, // 'B'
    {0x3E, 0x41, 0x41, 0x41, 0x22}, // 'C'
    {0x7F, 0x41, 0x41, 0x22, 0x1C}, // 'D'
    {0x7F, 0x49, 0x49, 0x49, 0x41}, // 'E'
    {0x7F, 0x09, 0x09, 0x01, 0x01}, // 'F'
    {0x3E, 0x41, 0x41, 0x51, 0x32}, // 'G'
    {0x7F, 0x08, 0x08, 0x08, 0x7F}, // 'H'
    {0x00, 0x41, 0x7F, 0x41, 0x00}, // 'I'
    {0x20, 0x40, 0x41, 0x3F, 0x01}, // 'J'
    {0x7F, 0x08, 0x14, 0x22, 0x41}, // 'K'
    {0x7F, 0x40, 0x40, 0x40, 0x40}, // 'L'
    {0x7F, 0x02, 0x04, 0x02, 0x7F}, // 'M'
    {0x7F, 0x04, 0x08, 0x10, 0x7F}, // 'N'
    {0x3E, 0x41, 0x41, 0x41, 0x3E}, // 'O'
    {0x7F, 0x09, 0x09, 0x09, 0x06}, // 'P'
    {0x3E, 0x41, 0x51, 0x21, 0x5E}, // 'Q'
    {0x7F, 0x09, 0x19, 0x29, 0x46}, // 'R'
    {0x46, 0x49, 0x49, 0x49, 0x31}, // 'S'
    {0x01, 0x01, 0x7F, 0x01, 0x01}, // 'T'
    {0x3F, 0x40, 0x40, 0x40, 0x3F}, // 'U'
    {0x1F, 0x20, 0x40, 0x20, 0x1F}, // 'V'
    {0x7F, 0x20, 0x18, 0x20, 0x7F}, // 'W'
    {0x63, 0x14, 0x08, 0x14, 0x63}, // 'X'
    {0x03, 0x04, 0x78, 0x04, 0x03}, // 'Y'
    {0x61, 0x51, 0x49, 0x45, 0x43}, // 'Z'
    {0x00, 0x00, 0x7F, 0x41, 0x41}, // '['
    {0x02, 0x04, 0x08, 0x10, 0x20}, // '\'
    {0x41, 0x41, 0x7F, 0x00, 0x00}, // ']'
    {0x04, 0x02, 0x01, 0x02, 0x04}, // '^'
    {0x40, 0x40, 0x40, 0x40, 0x40}, // '_'
    {0x00, 0x01, 0x02, 0x04, 0x00}, // '`'
    {0x20, 0x54, 0x54, 0x54, 0x78}, // 'a'
    {0x7F, 0x48, 0x44, 0x44, 0x38}, // 'b'
    {0x38, 0x44, 0x44, 0x44, 0x20}, // 'c'
    {0x38, 0x44, 0x44, 0x48, 0x7F}, // 'd'
    {0x38, 0x54, 0x54, 0x54, 0x18}, // 'e'
    {0x08, 0x7E, 0x09, 0x01, 0x02}, // 'f'
    {0x08, 0x14, 0x54, 0x54, 0x3C}, // 'g'
    {0x7F, 0x08, 0x04, 0x04, 0x78}, // 'h'
    {0x00, 0x44, 0x7D, 0x40, 0x00}, // 'i'
    {0x20, 0x40, 0x44, 0x3D, 0x00}, // 'j'
    {0x00, 0x7F, 0x10, 0x28, 0x44}, // 'k'
    {0x00, 0x41, 0x7F, 0x40, 0x00}, // 'l'
    {0x7C, 0x04, 0x18, 0x04, 0x78}, // 'm'
    {0x7C, 0x08, 0x04, 0x04, 0x78}, // 'n'
    {0x38, 0x44, 0x44, 0x44, 0x38}, // 'o'
    {0x7C, 0x14, 0x14, 0x14, 0x08}, // 'p'
    {0x08, 0x14, 0x14, 0x18, 0x7C}, // 'q'
    {0x7C, 0x08, 0x04, 0x04, 0x08}, // 'r'
    {0x48, 0x54, 0x54, 0x54, 0x20}, // 's'
    {0x04, 0x3F, 0x44, 0x40, 0x20}, // 't'
    {0x3C, 0x40, 0x40, 0x20, 0x7C}, // 'u'
    {0x1C, 0x20, 0x40, 0x20, 0x1C}, // 'v'
    {0x3C, 0x40, 0x30, 0x40, 0x3C}, // 'w'
    {0x44, 0x28, 0x10, 0x28, 0x44}, // 'x'
    {0x0C, 0x50, 0x50, 0x50, 0x3C}, // 'y'
    {0x44, 0x64, 0x54, 0x4C, 0x44}, // 'z'
    {0x00, 0x08, 0x36, 0x41, 0x00}, // '{'
    {0x00, 0x00, 0x7F, 0x00, 0x00}, // '|'
    {0x00, 0x41, 0x36, 0x08, 0x00}, // '}'
    {0x08, 0x08, 0x2A, 0x1C, 0x08}, // '~'
};

esp_panel::board::Board* g_board = nullptr;
esp_panel::drivers::LCD* g_lcd = nullptr;
uint16_t* g_canvas = nullptr;
bool g_ready = false;
ViewState g_lastRendered{};
bool g_hasRendered = false;

const Palette& getPalette(const ViewState& state) {
    return state.dark_mode ? kDarkPalette : kLightPalette;
}

void fillRect(int x, int y, int w, int h, uint16_t color) {
    if (g_canvas == nullptr || w <= 0 || h <= 0) {
        return;
    }
    const int x0 = std::max(0, x);
    const int y0 = std::max(0, y);
    const int x1 = std::min(kWidth, x + w);
    const int y1 = std::min(kHeight, y + h);
    for (int row = y0; row < y1; ++row) {
        uint16_t* dst = g_canvas + row * kWidth + x0;
        std::fill(dst, dst + (x1 - x0), color);
    }
}

void drawRectBorder(int x, int y, int w, int h, int thickness, uint16_t color) {
    fillRect(x, y, w, thickness, color);
    fillRect(x, y + h - thickness, w, thickness, color);
    fillRect(x, y, thickness, h, color);
    fillRect(x + w - thickness, y, thickness, h, color);
}

void drawLineThick(int x0, int y0, int x1, int y1, int radius, uint16_t color) {
    const int dx = std::abs(x1 - x0);
    const int sx = (x0 < x1) ? 1 : -1;
    const int dy = -std::abs(y1 - y0);
    const int sy = (y0 < y1) ? 1 : -1;
    int err = dx + dy;
    int cx = x0;
    int cy = y0;
    for (;;) {
        fillRect(cx - radius, cy - radius, radius * 2 + 1, radius * 2 + 1, color);
        if (cx == x1 && cy == y1) {
            break;
        }
        const int e2 = 2 * err;
        if (e2 >= dy) {
            err += dy;
            cx += sx;
        }
        if (e2 <= dx) {
            err += dx;
            cy += sy;
        }
    }
}

void drawChar(int x, int y, char c, int scale, uint16_t color) {
    const unsigned char uc = static_cast<unsigned char>(c);
    const uint8_t idx = (uc >= 0x20U && uc <= 0x7EU) ? static_cast<uint8_t>(uc - 0x20U) : 0U;
    const uint8_t* glyph = kFont5x7[idx];
    for (int col = 0; col < 5; ++col) {
        const uint8_t bits = glyph[col];
        for (int row = 0; row < 7; ++row) {
            if ((bits >> row) & 0x01U) {
                fillRect(x + col * scale, y + row * scale, scale, scale, color);
            }
        }
    }
}

void drawText(int x, int y, const char* text, int scale, uint16_t color, int maxWidthPx = kWidth) {
    if (text == nullptr) {
        return;
    }
    const int step = 6 * scale;
    int cx = x;
    for (const char* p = text; *p != '\0'; ++p) {
        if ((cx + 5 * scale - x) > maxWidthPx) {
            break;
        }
        drawChar(cx, y, *p, scale, color);
        cx += step;
    }
}

void drawForegroundDownArrow(int tipX, int tipY, uint16_t fillCol) {
    drawLineThick(tipX, tipY - 9, tipX, tipY, 2, kMarkerOutlineDark);
    drawLineThick(tipX - 7, tipY - 7, tipX, tipY, 2, kMarkerOutlineDark);
    drawLineThick(tipX + 7, tipY - 7, tipX, tipY, 2, kMarkerOutlineDark);

    for (int row = 0; row <= 6; ++row) {
        fillRect(tipX - row, tipY - 6 + row, row * 2 + 1, 1, fillCol);
    }
    fillRect(tipX - 2, tipY - 9, 5, 3, fillCol);
}

uint16_t computeRpm(uint16_t speedKmh, int8_t gear, uint8_t driveMode, uint16_t explicitRpm) {
    if (explicitRpm > 0U) {
        return std::min<uint16_t>(explicitRpm, kMaxRpm);
    }
    constexpr uint16_t kIdleRpm = 1300U;
    constexpr float kGearMult[7] = {0.0f, 235.0f, 145.0f, 102.0f, 76.0f, 59.0f, 48.0f};
    if (gear <= 0 || gear > 6) {
        return kIdleRpm;
    }
    const uint16_t spd = std::min<uint16_t>(speedKmh, kMaxSpeedKmh);
    const float modeBias = (driveMode == 2U) ? 1.06f : ((driveMode == 0U) ? 0.94f : 1.00f);
    const float raw = static_cast<float>(kIdleRpm) + static_cast<float>(spd) * kGearMult[gear] * modeBias;
    return static_cast<uint16_t>(std::min<float>(std::max<float>(raw, static_cast<float>(kIdleRpm)),
                                                   static_cast<float>(kMaxRpm)));
}

float computeEconomyKmpl(uint16_t speedKmh, int8_t gear, uint16_t rpm, uint8_t driveMode, float explicitKmpl) {
    if (explicitKmpl > 0.0f) {
        return explicitKmpl;
    }
    if (gear <= 0 || gear > 6 || speedKmh == 0U) {
        return 0.0f;
    }
    constexpr float kBaseKmpl[7] = {0.0f, 16.0f, 22.0f, 27.0f, 31.0f, 34.0f, 35.0f};
    constexpr float kCruiseKmh[7] = {0.0f, 22.0f, 40.0f, 60.0f, 80.0f, 100.0f, 115.0f};

    float kmpl = kBaseKmpl[gear];
    const float diff = static_cast<float>(speedKmh) - kCruiseKmh[gear];
    float penalty = (diff * diff) * 0.0012f;
    if (speedKmh > kOverspeedKmh) {
        penalty += static_cast<float>(speedKmh - kOverspeedKmh) * 0.08f;
    }
    if (rpm > 6500U) {
        penalty += static_cast<float>(rpm - 6500U) * 0.0018f;
    }
    const float modeMult = (driveMode == 0U) ? 1.08f : ((driveMode == 2U) ? 0.90f : 1.00f);
    return std::min<float>(45.0f, std::max<float>(6.0f, (kmpl - penalty) * modeMult));
}

void drawTurnArrow(int x, int y, bool left, uint16_t color) {
    if (left) {
        drawLineThick(x + 40, y + 15, x + 10, y + 15, 3, color);
        drawLineThick(x + 20, y + 6, x + 8, y + 15, 3, color);
        drawLineThick(x + 20, y + 24, x + 8, y + 15, 3, color);
    } else {
        drawLineThick(x + 8, y + 15, x + 38, y + 15, 3, color);
        drawLineThick(x + 28, y + 6, x + 40, y + 15, 3, color);
        drawLineThick(x + 28, y + 24, x + 40, y + 15, 3, color);
    }
}

void drawBluetoothIcon(int x, int y, uint16_t color) {
    drawLineThick(x + 12, y + 2, x + 12, y + 25, 2, color);
    drawLineThick(x + 12, y + 2, x + 19, y + 8, 2, color);
    drawLineThick(x + 19, y + 8, x + 6, y + 19, 2, color);
    drawLineThick(x + 6, y + 8, x + 19, y + 19, 2, color);
    drawLineThick(x + 19, y + 19, x + 12, y + 25, 2, color);
}

void drawAbsIcon(int x, int y, uint16_t color) {
    drawRectBorder(x + 2, y + 4, 24, 20, 2, color);
    drawText(x + 5, y + 10, "ABS", 1, color, 20);
}

void drawHighBeamIcon(int x, int y, uint16_t color) {
    drawLineThick(x + 4, y + 7, x + 11, y + 7, 2, color);
    drawLineThick(x + 4, y + 14, x + 11, y + 14, 2, color);
    drawLineThick(x + 4, y + 21, x + 11, y + 21, 2, color);
    drawLineThick(x + 15, y + 6, x + 22, y + 14, 2, color);
    drawLineThick(x + 22, y + 14, x + 15, y + 22, 2, color);
}

void drawPhoneIcon(int x, int y, uint16_t color) {
    drawLineThick(x + 4, y + 4, x + 9, y + 3, 2, color);
    drawLineThick(x + 9, y + 3, x + 11, y + 9, 2, color);
    drawLineThick(x + 11, y + 9, x + 8, y + 11, 2, color);
    drawLineThick(x + 8, y + 11, x + 11, y + 14, 2, color);
    drawLineThick(x + 11, y + 14, x + 13, y + 11, 2, color);
    drawLineThick(x + 13, y + 11, x + 18, y + 13, 2, color);
    drawLineThick(x + 18, y + 13, x + 17, y + 18, 2, color);
    drawLineThick(x + 17, y + 18, x + 4, y + 4, 2, color);
}

void drawPhoneBuzzingIcon(int x, int y, uint16_t color, uint8_t phase) {
    // Center handset in red
    drawPhoneIcon(x, y, color);

    // Inner curved vibration arcs (always visible while ringing)
    drawLineThick(x - 4, y + 6, x - 6, y + 11, 1, color);
    drawLineThick(x - 6, y + 11, x - 4, y + 16, 1, color);

    drawLineThick(x + 24, y + 6, x + 26, y + 11, 1, color);
    drawLineThick(x + 26, y + 11, x + 24, y + 16, 1, color);

    // Outer curved vibration arcs (pulse every 250 ms for live buzzing effect)
    if ((phase & 0x01U) != 0U) {
        drawLineThick(x - 8, y + 3, x - 11, y + 11, 1, color);
        drawLineThick(x - 11, y + 11, x - 8, y + 19, 1, color);

        drawLineThick(x + 28, y + 3, x + 31, y + 11, 1, color);
        drawLineThick(x + 31, y + 11, x + 28, y + 19, 1, color);
    }
}

void drawMessageIcon(int x, int y, uint16_t color) {
    drawRectBorder(x + 2, y + 4, 18, 14, 2, color);
    drawLineThick(x + 3, y + 5, x + 11, y + 11, 1, color);
    drawLineThick(x + 19, y + 5, x + 11, y + 11, 1, color);
}

void drawFuelPumpIcon(int x, int y, uint16_t color) {
    drawRectBorder(x + 3, y + 4, 11, 15, 2, color);
    drawLineThick(x + 5, y + 8, x + 12, y + 8, 1, color);
    drawLineThick(x + 14, y + 8, x + 18, y + 12, 2, color);
    drawLineThick(x + 18, y + 12, x + 18, y + 18, 2, color);
    drawLineThick(x + 1, y + 19, x + 16, y + 19, 2, color);
}

void drawBatteryIcon(int x, int y, uint16_t color) {
    drawRectBorder(x + 2, y + 6, 16, 13, 2, color);
    fillRect(x + 18, y + 10, 3, 5, color);
    drawLineThick(x + 6, y + 12, x + 10, y + 12, 1, color);
    drawLineThick(x + 8, y + 10, x + 8, y + 14, 1, color);
}

void drawLowWarningTriangle(int x, int y, uint16_t redColor) {
    drawLineThick(x + 10, y + 2, x + 2, y + 18, 2, redColor);
    drawLineThick(x + 10, y + 2, x + 18, y + 18, 2, redColor);
    drawLineThick(x + 2, y + 18, x + 18, y + 18, 2, redColor);
    drawLineThick(x + 10, y + 7, x + 10, y + 12, 2, redColor);
    fillRect(x + 9, y + 14, 2, 2, redColor);
}

void drawRpmBar(int x, int y, int w, int h, uint16_t rpm, const Palette& pal) {
    const int barY = y + 9;
    const int barH = h - 10;
    const int innerW = w - 6;
    const int barX0 = x + 3;

    fillRect(x, barY, w, barH, pal.track);
    drawRectBorder(x, barY, w, barH, 2, pal.border);

    const int gMaxW = (innerW * static_cast<int>(kRpmGreenMax)) / static_cast<int>(kMaxRpm);
    const int nMaxW = (innerW * static_cast<int>(kRpmNormalMax)) / static_cast<int>(kMaxRpm);

    if (gMaxW > 0) {
        fillRect(barX0, barY + 2, gMaxW, barH - 4, pal.green_col);
    }
    if (nMaxW > gMaxW) {
        fillRect(barX0 + gMaxW, barY + 2, nMaxW - gMaxW, barH - 4, pal.normal_zone);
    }
    if (innerW > nMaxW) {
        fillRect(barX0 + nMaxW, barY + 2, innerW - nMaxW, barH - 4, pal.red_col);
    }

    for (uint16_t r = 500U; r < kMaxRpm; r += 500U) {
        const int tx = barX0 + (innerW * static_cast<int>(r)) / static_cast<int>(kMaxRpm);
        const bool major = (r % 1000U == 0U);
        fillRect(tx, barY + 2, major ? 2 : 1, barH - 4, pal.muted);
    }

    const uint16_t clamped = std::min<uint16_t>(rpm, kMaxRpm);
    const int ptrX = barX0 + (innerW * static_cast<int>(clamped)) / static_cast<int>(kMaxRpm);
    fillRect(ptrX - 2, barY + 1, 5, barH - 2, kMarkerOutlineDark);
    fillRect(ptrX - 1, barY + 1, 3, barH - 2, pal.slider_col);
    drawForegroundDownArrow(ptrX, barY, pal.slider_col);
}

void drawSpeedometerScale(int cx, int cy, uint16_t speedKmh, const Palette& pal) {
    constexpr float kStartDeg = 198.0f;
    constexpr float kSweepDeg = 144.0f;
    constexpr float kDeg2Rad = 0.0174532925f;
    constexpr float kArcRadius = 102.0f;
    constexpr float kTickOuter = 96.0f;

    constexpr int kSteps = 120;
    for (int i = 0; i < kSteps; ++i) {
        const float t0 = static_cast<float>(i) / static_cast<float>(kSteps);
        const float t1 = static_cast<float>(i + 1) / static_cast<float>(kSteps);
        const float spdMid = 0.5f * (t0 + t1) * static_cast<float>(kMaxSpeedKmh);

        uint16_t segCol = pal.green_col;
        if (spdMid > static_cast<float>(kSpeedNormalMax)) {
            segCol = pal.red_col;
        } else if (spdMid > static_cast<float>(kSpeedGreenMax)) {
            segCol = pal.normal_zone;
        }

        const float a0 = (kStartDeg + t0 * kSweepDeg) * kDeg2Rad;
        const float a1 = (kStartDeg + t1 * kSweepDeg) * kDeg2Rad;
        const int x0 = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(a0) * kArcRadius));
        const int y0 = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(a0) * kArcRadius));
        const int x1 = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(a1) * kArcRadius));
        const int y1 = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(a1) * kArcRadius));
        drawLineThick(x0, y0, x1, y1, 2, segCol);
    }

    for (uint16_t s = 0U; s <= kMaxSpeedKmh; s += 15U) {
        const float frac = static_cast<float>(s) / static_cast<float>(kMaxSpeedKmh);
        const float ang = (kStartDeg + frac * kSweepDeg) * kDeg2Rad;
        const bool major = (s == 0U) || (s == 60U) || (s == 120U) || (s == 180U);
        const float rIn = major ? 84.0f : 90.0f;
        const uint16_t tCol = (s >= kSpeedNormalMax)
                                  ? pal.red_col
                                  : ((s > kSpeedGreenMax) ? pal.normal_zone : pal.green_col);
        const int x0 = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(ang) * rIn));
        const int y0 = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(ang) * rIn));
        const int x1 = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(ang) * kTickOuter));
        const int y1 = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(ang) * kTickOuter));
        drawLineThick(x0, y0, x1, y1, major ? 2 : 1, tCol);
    }

    auto drawScaleMark = [&](uint16_t markVal, const char* txt, uint16_t col, int dx, int dy) {
        const float frac = static_cast<float>(markVal) / static_cast<float>(kMaxSpeedKmh);
        const float ang = (kStartDeg + frac * kSweepDeg) * kDeg2Rad;
        const int lx = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(ang) * 116.0f)) + dx;
        const int ly = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(ang) * 116.0f)) + dy;
        drawText(lx, ly, txt, 2, col, 48);
    };
    drawScaleMark(0U, "0", pal.green_col, -10, -4);
    drawScaleMark(60U, "60", pal.green_col, -16, -14);
    drawScaleMark(120U, "120", pal.red_col, -10, -14);
    drawScaleMark(180U, "180", pal.red_col, -8, -4);

    const uint16_t clampedSpd = std::min<uint16_t>(speedKmh, kMaxSpeedKmh);
    const float pAng = (kStartDeg + (static_cast<float>(clampedSpd) / static_cast<float>(kMaxSpeedKmh)) * kSweepDeg) * kDeg2Rad;
    const int px0 = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(pAng) * 74.0f));
    const int py0 = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(pAng) * 74.0f));
    const int px1 = static_cast<int>(std::lround(static_cast<float>(cx) + std::cos(pAng) * (kArcRadius + 4.0f)));
    const int py1 = static_cast<int>(std::lround(static_cast<float>(cy) + std::sin(pAng) * (kArcRadius + 4.0f)));

    drawLineThick(px0, py0, px1, py1, 4, kMarkerOutlineDark);
    drawLineThick(px0, py0, px1, py1, 2, pal.slider_col);
    fillRect(px1 - 4, py1 - 4, 9, 9, kMarkerOutlineDark);
    fillRect(px1 - 3, py1 - 3, 7, 7, pal.slider_col);
}

void drawFuelSegments(int x, int y, int w, int h, uint8_t fuelPct, const Palette& pal) {
    constexpr int kSegCount = 10;
    constexpr int kGap = 4;
    const int segW = (w - kGap * (kSegCount - 1)) / kSegCount;
    const int blockTop = y + 9;
    const int blockH = std::max(8, h - 9);
    const uint8_t clamped = std::min<uint8_t>(fuelPct, 100U);

    int activeIdx = (static_cast<int>(clamped) * kSegCount) / 100;
    if (activeIdx >= kSegCount) {
        activeIdx = kSegCount - 1;
    }

    for (int i = 0; i < kSegCount; ++i) {
        const int sx = x + i * (segW + kGap);
        const uint16_t zoneCol = (i <= 1) ? pal.red_col : ((i <= 5) ? pal.normal_zone : pal.green_col);
        fillRect(sx, blockTop, segW, blockH, zoneCol);
        drawRectBorder(sx, blockTop, segW, blockH, 1, pal.border);
    }

    const int markerX = x + activeIdx * (segW + kGap) + segW / 2;
    fillRect(markerX - 2, blockTop, 5, blockH, kMarkerOutlineDark);
    fillRect(markerX - 1, blockTop, 3, blockH, pal.slider_col);
    drawForegroundDownArrow(markerX, blockTop, pal.slider_col);
}

void drawManeuverIcon(int boxX, int boxY, int boxSize, nav_proto::NavManeuver maneuver, nav_proto::NavStatus status,
                      const Palette& pal) {
    fillRect(boxX, boxY, boxSize, boxSize, pal.card_alt);
    drawRectBorder(boxX, boxY, boxSize, boxSize, 2, pal.border);

    const int cx = boxX + boxSize / 2;
    const int cy = boxY + boxSize / 2;
    const uint16_t accent = (status == nav_proto::NavStatus::REROUTING)
                                ? pal.abs_amber
                                : ((status == nav_proto::NavStatus::ARRIVED) ? pal.green_col : pal.text);

    if (status == nav_proto::NavStatus::IDLE || maneuver == nav_proto::NavManeuver::NONE) {
        drawRectBorder(cx - 24, cy - 24, 48, 48, 3, pal.muted);
        fillRect(cx - 5, cy - 5, 10, 10, pal.muted);
        return;
    }

    switch (maneuver) {
        case nav_proto::NavManeuver::ARRIVE:
            fillRect(cx - 22, cy - 22, 44, 44, accent);
            fillRect(cx - 11, cy - 11, 22, 22, pal.card_alt);
            break;
        case nav_proto::NavManeuver::LEFT:
        case nav_proto::NavManeuver::SHARP_LEFT:
        case nav_proto::NavManeuver::SLIGHT_LEFT:
        case nav_proto::NavManeuver::KEEP_LEFT:
        case nav_proto::NavManeuver::EXIT_LEFT:
            drawLineThick(cx + 20, cy + 32, cx + 20, cy, 4, accent);
            drawLineThick(cx + 20, cy, cx - 24, cy, 4, accent);
            drawLineThick(cx - 24, cy, cx - 8, cy - 14, 4, accent);
            drawLineThick(cx - 24, cy, cx - 8, cy + 14, 4, accent);
            break;
        case nav_proto::NavManeuver::RIGHT:
        case nav_proto::NavManeuver::SHARP_RIGHT:
        case nav_proto::NavManeuver::SLIGHT_RIGHT:
        case nav_proto::NavManeuver::KEEP_RIGHT:
        case nav_proto::NavManeuver::EXIT_RIGHT:
            drawLineThick(cx - 20, cy + 32, cx - 20, cy, 4, accent);
            drawLineThick(cx - 20, cy, cx + 24, cy, 4, accent);
            drawLineThick(cx + 24, cy, cx + 8, cy - 14, 4, accent);
            drawLineThick(cx + 24, cy, cx + 8, cy + 14, 4, accent);
            break;
        case nav_proto::NavManeuver::UTURN_LEFT:
        case nav_proto::NavManeuver::UTURN_RIGHT:
            drawLineThick(cx + 16, cy + 30, cx + 16, cy - 16, 4, accent);
            drawLineThick(cx + 16, cy - 16, cx - 16, cy - 16, 4, accent);
            drawLineThick(cx - 16, cy - 16, cx - 16, cy + 20, 4, accent);
            drawLineThick(cx - 16, cy + 20, cx - 28, cy + 6, 4, accent);
            drawLineThick(cx - 16, cy + 20, cx - 4, cy + 6, 4, accent);
            break;
        case nav_proto::NavManeuver::ROUNDABOUT:
            drawRectBorder(cx - 20, cy - 20, 40, 40, 5, accent);
            drawLineThick(cx, cy - 20, cx, cy - 38, 4, accent);
            drawLineThick(cx, cy - 38, cx - 10, cy - 26, 4, accent);
            drawLineThick(cx, cy - 38, cx + 10, cy - 26, 4, accent);
            break;
        default:
            drawLineThick(cx, cy + 32, cx, cy - 30, 4, accent);
            drawLineThick(cx, cy - 30, cx - 16, cy - 12, 4, accent);
            drawLineThick(cx, cy - 30, cx + 16, cy - 12, 4, accent);
            break;
    }
}

void formatDistance(uint32_t meters, char* out, size_t outLen) {
    if (meters >= 1000U) {
        const unsigned whole = meters / 1000U;
        const unsigned tenth = (meters % 1000U) / 100U;
        std::snprintf(out, outLen, "%u.%u km", whole, tenth);
    } else {
        std::snprintf(out, outLen, "%lu m", static_cast<unsigned long>(meters));
    }
}

bool viewEquals(const ViewState& a, const ViewState& b) {
    return a.ble_ready == b.ble_ready &&
           a.ble_connected == b.ble_connected &&
           a.advertising == b.advertising &&
           a.rx_ok == b.rx_ok &&
           a.tx_ntf == b.tx_ntf &&
           a.turn_dir == b.turn_dir &&
           a.speed_kmh == b.speed_kmh &&
           a.overspeed_alert == b.overspeed_alert &&
           a.gear == b.gear &&
           a.rpm == b.rpm &&
           a.drive_mode == b.drive_mode &&
           std::fabs(a.tank_capacity_l - b.tank_capacity_l) < 0.05f &&
           std::fabs(a.fuel_liters - b.fuel_liters) < 0.05f &&
           std::fabs(a.battery_v_12_6 - b.battery_v_12_6) < 0.05f &&
           std::fabs(a.fuel_economy_kmpl - b.fuel_economy_kmpl) < 0.05f &&
           a.est_range_km == b.est_range_km &&
           a.abs_active == b.abs_active &&
           a.highbeam_active == b.highbeam_active &&
           a.call_ringing == b.call_ringing &&
           a.call_count == b.call_count &&
           a.message_count == b.message_count &&
           a.theme_auto_mode == b.theme_auto_mode &&
           a.dark_mode == b.dark_mode &&
           std::strcmp(a.device_name, b.device_name) == 0 &&
           std::strcmp(a.mac_addr, b.mac_addr) == 0 &&
           a.nav.seq == b.nav.seq &&
           a.nav.status == b.nav.status &&
           a.nav.maneuver == b.nav.maneuver &&
           a.nav.roundabout_exit == b.nav.roundabout_exit &&
           a.nav.dist_to_turn_m == b.nav.dist_to_turn_m &&
           a.nav.eta_min == b.nav.eta_min &&
           a.nav.rem_dist_100m == b.nav.rem_dist_100m &&
           std::strcmp(a.nav.street, b.nav.street) == 0 &&
           a.tel.batt_mv == b.tel.batt_mv &&
           a.tel.batt_pct == b.tel.batt_pct &&
           a.tel.fuel_mv == b.tel.fuel_mv &&
           a.tel.fuel_pct == b.tel.fuel_pct &&
           a.tel.flags == b.tel.flags;
}

} // namespace

bool init() {
    if (g_ready) {
        return true;
    }

    g_canvas = static_cast<uint16_t*>(heap_caps_malloc(kCanvasBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT));
    if (g_canvas == nullptr) {
        Serial.println("[LCD] ERROR: Failed to allocate 768 KB RGB565 PSRAM canvas");
        return false;
    }

    g_board = new esp_panel::board::Board();
    if (g_board == nullptr || !g_board->init()) {
        Serial.println("[LCD] ERROR: Waveshare Board init() failed");
        return false;
    }

    g_lcd = g_board->getLCD();
    if (g_lcd == nullptr) {
        Serial.println("[LCD] ERROR: Board LCD handle is null");
        return false;
    }

    auto* lcdBus = g_lcd->getBus();
    if (lcdBus != nullptr && lcdBus->getBasicAttributes().type == ESP_PANEL_BUS_TYPE_RGB) {
        static_cast<esp_panel::drivers::BusRGB*>(lcdBus)->configRGB_BounceBufferSize(g_lcd->getFrameWidth() * 10);
    }

    if (!g_board->begin()) {
        Serial.println("[LCD] ERROR: Waveshare Board begin() failed");
        return false;
    }

    g_ready = true;
    g_hasRendered = false;
    Serial.printf("[LCD] Ready: %dx%d RGB565 (PSRAM total=%u B, free=%u B)\n",
                  g_lcd->getFrameWidth(),
                  g_lcd->getFrameHeight(),
                  static_cast<unsigned>(ESP.getPsramSize()),
                  static_cast<unsigned>(ESP.getFreePsram()));
    return true;
}

bool isReady() {
    return g_ready;
}

void render(const ViewState& state, bool force) {
    if (!g_ready || g_lcd == nullptr || g_canvas == nullptr) {
        return;
    }
    const uint8_t ringPhase = static_cast<uint8_t>((millis() / 250UL) & 0x03UL);
    static uint8_t s_lastRingPhase = 0xFFU;
    if (!force && g_hasRendered && viewEquals(state, g_lastRendered) &&
        (!state.call_ringing || ringPhase == s_lastRingPhase)) {
        return;
    }
    g_lastRendered = state;
    g_hasRendered = true;
    s_lastRingPhase = ringPhase;

    const Palette& pal = getPalette(state);

    const uint8_t fuelPct = std::min<uint8_t>(state.tel.fuel_pct, 100U);
    const uint8_t battPct = std::min<uint8_t>(state.tel.batt_pct, 100U);
    const float tankCapL = (state.tank_capacity_l > 0.1f) ? state.tank_capacity_l : 20.0f;
    const float fuelLiters = (state.fuel_liters > 0.0f || fuelPct == 0U)
                                 ? std::min<float>(tankCapL, std::max<float>(0.0f, state.fuel_liters))
                                 : (static_cast<float>(fuelPct) / 100.0f) * tankCapL;
    const float battV126 = (state.battery_v_12_6 > 0.0f || battPct == 0U)
                               ? std::min<float>(kBatteryDisplayMaxV, std::max<float>(0.0f, state.battery_v_12_6))
                               : (static_cast<float>(battPct) / 100.0f) * kBatteryDisplayMaxV;

    const bool lowFuel = (fuelPct <= 10U) || ((state.tel.flags & telemetry_proto::kFlagLowFuel) != 0U);
    const bool lowBatt = (battPct <= 10U) || ((state.tel.flags & telemetry_proto::kFlagLowBattery) != 0U);

    const uint16_t speedKmh = std::min<uint16_t>(state.speed_kmh, kMaxSpeedKmh);
    const bool overspeed = (speedKmh > kOverspeedKmh) || (state.overspeed_alert && speedKmh > kOverspeedKmh);
    const int8_t gearClamped = (state.gear < 0) ? 0 : ((state.gear > 6) ? 6 : state.gear);
    const uint16_t rpmVal = computeRpm(speedKmh, gearClamped, state.drive_mode, state.rpm);
    const float economyKmpl = computeEconomyKmpl(speedKmh, gearClamped, rpmVal, state.drive_mode, state.fuel_economy_kmpl);
    const uint16_t estRangeKm = (state.est_range_km > 0U || economyKmpl <= 0.0f)
                                    ? state.est_range_km
                                    : static_cast<uint16_t>(std::lround(std::min<float>(999.0f, fuelLiters * economyKmpl)));

    // 1. Neutral phone canvas
    fillRect(0, 0, kWidth, kHeight, pal.bg);

    // 2. Top status & tell-tale bar (y = 8..52)
    fillRect(12, 8, 776, 44, pal.card);
    drawRectBorder(12, 8, 776, 44, 1, pal.border);

    const bool leftActive = (state.turn_dir == -1) || (state.turn_dir == 2);
    const bool rightActive = (state.turn_dir == 1) || (state.turn_dir == 2);
    drawTurnArrow(20, 14, true, leftActive ? pal.green_col : pal.grey_off);
    drawTurnArrow(734, 14, false, rightActive ? pal.green_col : pal.grey_off);

    drawBluetoothIcon(82, 17, state.ble_connected ? pal.green_col : pal.grey_off);

    if (state.abs_active) {
        drawAbsIcon(118, 17, pal.abs_amber);
    }
    if (state.highbeam_active) {
        drawHighBeamIcon(154, 17, pal.hi_blue);
    }

    char cntBuf[16]{};
    if (state.call_ringing) {
        drawPhoneBuzzingIcon(198, 18, pal.red_col, ringPhase);
    } else {
        drawPhoneIcon(198, 18, (state.call_count > 0U) ? pal.abs_amber : pal.text);
    }
    std::snprintf(cntBuf, sizeof(cntBuf), "%u", static_cast<unsigned>(state.call_count));
    drawText(234, 22, cntBuf, 2, state.call_ringing ? pal.red_col : pal.text, 44);

    drawMessageIcon(282, 18, (state.message_count > 0U) ? pal.abs_amber : pal.text);
    std::snprintf(cntBuf, sizeof(cntBuf), "%u", static_cast<unsigned>(state.message_count));
    drawText(308, 22, cntBuf, 2, pal.text, 56);

    const char* modeStr = "NORM";
    uint16_t modeCol = pal.text;
    if (state.drive_mode == 0U) {
        modeStr = "ECO";
        modeCol = pal.green_col;
    } else if (state.drive_mode == 2U) {
        modeStr = "SPRT";
        modeCol = pal.red_col;
    }
    fillRect(382, 16, 68, 28, pal.card_alt);
    drawRectBorder(382, 16, 68, 28, 1, pal.border);
    drawText(392, 23, modeStr, 2, modeCol, 52);

    drawText(638, 23, state.theme_auto_mode ? "AUTO" : "MAN", 2, pal.muted, 84);

    // 3. RPM bar + compact N..6 gear box (y = 60..104)
    fillRect(12, 60, 694, 44, pal.card);
    drawRectBorder(12, 60, 694, 44, 1, pal.border);
    drawRpmBar(22, 64, 530, 35, rpmVal, pal);

    char rpmBuf[24]{};
    std::snprintf(rpmBuf, sizeof(rpmBuf), "%u RPM", static_cast<unsigned>(rpmVal));
    drawText(564, 75, rpmBuf, 2, (rpmVal > kRpmNormalMax) ? pal.red_col : pal.text, 134);

    fillRect(716, 60, 72, 44, pal.card_alt);
    drawRectBorder(716, 60, 72, 44, 2, (gearClamped == 0) ? pal.green_col : pal.border);
    char gearBuf[4]{};
    if (gearClamped == 0) {
        std::snprintf(gearBuf, sizeof(gearBuf), "N");
        drawText(743, 71, gearBuf, 3, pal.green_col, 28);
    } else {
        std::snprintf(gearBuf, sizeof(gearBuf), "%d", static_cast<int>(gearClamped));
        drawText(743, 71, gearBuf, 3, pal.text, 28);
    }

    // 4. Left card: 40.0 L Fuel + 12.6 V Battery (x = 12, y = 112, w = 224, h = 358)
    fillRect(12, 112, 224, 358, pal.card);
    drawRectBorder(12, 112, 224, 358, 1, pal.border);

    drawFuelPumpIcon(24, 128, lowFuel ? pal.red_col : pal.text);
    char fuelPctBuf[16]{};
    std::snprintf(fuelPctBuf, sizeof(fuelPctBuf), "%u%%", static_cast<unsigned>(fuelPct));
    drawText(54, 125, fuelPctBuf, 3, lowFuel ? pal.red_col : pal.text, 120);
    if (lowFuel) {
        drawLowWarningTriangle(196, 128, pal.red_col);
    }

    char fuelLitBuf[32]{};
    std::snprintf(fuelLitBuf, sizeof(fuelLitBuf), "%.1f / %.0f L",
                  static_cast<double>(fuelLiters), static_cast<double>(tankCapL));
    drawText(24, 162, fuelLitBuf, 2, pal.muted, 198);
    drawFuelSegments(24, 184, 200, 32, fuelPct, pal);

    fillRect(24, 266, 200, 2, pal.border);

    drawBatteryIcon(24, 294, lowBatt ? pal.red_col : pal.text);
    char battVoltBuf[20]{};
    std::snprintf(battVoltBuf, sizeof(battVoltBuf), "%.1fV", static_cast<double>(battV126));
    drawText(54, 291, battVoltBuf, 3, lowBatt ? pal.red_col : pal.text, 130);
    if (lowBatt) {
        drawLowWarningTriangle(196, 294, pal.red_col);
    }

    char battSubBuf[32]{};
    std::snprintf(battSubBuf, sizeof(battSubBuf), "%u%% (MAX %.1fV)",
                  static_cast<unsigned>(battPct), static_cast<double>(kBatteryDisplayMaxV));
    drawText(24, 328, battSubBuf, 2, pal.muted, 200);

    // 5. Center card: 0..180 km/h Speedometer + FUEL RANGE / EST RANGE
    fillRect(248, 112, 304, 358, pal.card);
    drawRectBorder(248, 112, 304, 358, overspeed ? 2 : 1, overspeed ? pal.red_col : pal.border);

    drawSpeedometerScale(400, 248, speedKmh, pal);

    char spdBuf[12]{};
    std::snprintf(spdBuf, sizeof(spdBuf), "%u", static_cast<unsigned>(speedKmh));
    const int spdLen = static_cast<int>(std::strlen(spdBuf));
    const int spdX = 400 - (spdLen * 18) / 2;
    drawText(spdX, 206, spdBuf, 3, overspeed ? pal.red_col : pal.text, 140);
    drawText(376, 236, "km/h", 2, pal.muted, 80);

    if (overspeed) {
        fillRect(318, 260, 164, 22, pal.red_col);
        drawText(328, 265, "HIGH SPEED >120", 2, makeRgb565(0xFF, 0xFF, 0xFF), 148);
    }

    fillRect(264, 358, 272, 2, pal.border);

    char econBuf[40]{};
    if (gearClamped == 0 || speedKmh == 0U) {
        std::snprintf(econBuf, sizeof(econBuf), "FUEL RANGE: --.- km/L");
    } else {
        std::snprintf(econBuf, sizeof(econBuf), "FUEL RANGE: %.1f km/L", static_cast<double>(economyKmpl));
    }
    drawText(264, 376, econBuf, 2, pal.green_col, 272);

    char rngBuf[40]{};
    std::snprintf(rngBuf, sizeof(rngBuf), "EST RANGE: %u km", static_cast<unsigned>(estRangeKm));
    drawText(264, 412, rngBuf, 2, pal.text, 272);

    // 6. Right card: Turn-by-turn Navigation (x = 564, y = 112, w = 224, h = 358)
    fillRect(564, 112, 224, 358, pal.card);
    drawRectBorder(564, 112, 224, 358, 1, pal.border);
    drawText(580, 126, "NAVIGATION", 2, pal.muted, 192);

    drawManeuverIcon(628, 152, 96, state.nav.maneuver, state.nav.status, pal);

    const char* manTitle = "STANDBY";
    if (state.nav.status != nav_proto::NavStatus::IDLE) {
        switch (state.nav.maneuver) {
            case nav_proto::NavManeuver::LEFT:
            case nav_proto::NavManeuver::SHARP_LEFT:
                manTitle = "TURN LEFT";
                break;
            case nav_proto::NavManeuver::RIGHT:
            case nav_proto::NavManeuver::SHARP_RIGHT:
                manTitle = "TURN RIGHT";
                break;
            case nav_proto::NavManeuver::SLIGHT_LEFT:
            case nav_proto::NavManeuver::KEEP_LEFT:
                manTitle = "SLIGHT LEFT";
                break;
            case nav_proto::NavManeuver::SLIGHT_RIGHT:
            case nav_proto::NavManeuver::KEEP_RIGHT:
                manTitle = "SLIGHT RIGHT";
                break;
            case nav_proto::NavManeuver::UTURN_LEFT:
            case nav_proto::NavManeuver::UTURN_RIGHT:
                manTitle = "U-TURN";
                break;
            case nav_proto::NavManeuver::ARRIVE:
                manTitle = "ARRIVED";
                break;
            default:
                manTitle = "STRAIGHT";
                break;
        }
    }
    drawText(580, 260, manTitle, 2, (state.nav.status == nav_proto::NavStatus::IDLE) ? pal.muted : pal.text, 192);

    char navDistBuf[24]{};
    if (state.nav.status == nav_proto::NavStatus::IDLE) {
        std::snprintf(navDistBuf, sizeof(navDistBuf), "---");
    } else {
        formatDistance(state.nav.dist_to_turn_m, navDistBuf, sizeof(navDistBuf));
    }
    drawText(580, 290, navDistBuf, 3, (state.nav.status == nav_proto::NavStatus::IDLE) ? pal.muted : pal.text, 192);

    const char* streetLine = (state.nav.street[0] != '\0')
                                 ? state.nav.street
                                 : ((state.nav.status == nav_proto::NavStatus::IDLE) ? "Awaiting Route" : "Unnamed Road");
    drawText(580, 336, streetLine, 2, pal.text, 192);

    if (state.nav.status != nav_proto::NavStatus::IDLE && state.nav.eta_min > 0U) {
        char etaBuf[24]{};
        std::snprintf(etaBuf, sizeof(etaBuf), "ETA %u min", static_cast<unsigned>(state.nav.eta_min));
        drawText(580, 370, etaBuf, 2, pal.muted, 192);
    }

    g_lcd->drawBitmap(0, 0, kWidth, kHeight, reinterpret_cast<const uint8_t*>(g_canvas));
}

} // namespace cluster_display

#else

namespace cluster_display {

bool init() {
    return true;
}

bool isReady() {
    return false;
}

void render(const ViewState&, bool) {}

} // namespace cluster_display

#endif
