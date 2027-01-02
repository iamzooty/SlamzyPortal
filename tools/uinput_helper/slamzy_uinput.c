/*
 * SLAMZY PORTAL — Native /dev/uinput Bridge Helper (arm64-v8a)
 *
 * Executed by the uid=0 SlamzyDaemonMain (or via su fallback) and bundled as
 * lib/arm64-v8a/libslamzy_uinput.so inside slamzy-node.apk.
 * Reads little-endian binary frames from stdin and injects events into
 * virtual Linux /dev/uinput devices (Touch, Keyboard, Gamepad).
 *
 * Compile with Android NDK (API 29+):
 *   aarch64-linux-android29-clang -O2 -Wall -Wextra -Werror -fPIE -pie \
 *       tools/uinput_helper/slamzy_uinput.c -o libslamzy_uinput.so
 */

#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define CMD_CREATE_DEVICE  0x01
#define CMD_INPUT_EVENT    0x02
#define CMD_DESTROY_DEVICE 0x03
#define CMD_RELEASE_ALL    0x04
#define CMD_TOUCH_DOWN     0x10
#define CMD_TOUCH_MOVE     0x11
#define CMD_TOUCH_UP       0x12
#define CMD_KEY_EVENT      0x13
#define CMD_GAMEPAD_EVENT  0x14
#define CMD_SHUTDOWN       0xFF

#define DEV_TOUCH    1
#define DEV_KEYBOARD 2
#define DEV_GAMEPAD  3
#define DEV_SLOT_MAX 4

#define MAX_MT_SLOTS 10
#define MAX_TRACKED_KEYS 512

#ifdef __ANDROID__
typedef int ioctl_req_t;
#else
typedef unsigned long ioctl_req_t;
#endif

static int g_fds[DEV_SLOT_MAX] = { -1, -1, -1, -1 };
static uint8_t g_slot_active[MAX_MT_SLOTS];
static uint8_t g_held_keys[MAX_TRACKED_KEYS];
static int g_touch_width = 1920;
static int g_touch_height = 1080;
static volatile sig_atomic_t g_running = 1;

static void handle_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static uint16_t read_u16_le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static int16_t read_s16_le(const uint8_t *p) {
    return (int16_t)read_u16_le(p);
}

static uint32_t read_u32_le(const uint8_t *p) {
    return (uint32_t)p[0]
         | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16)
         | ((uint32_t)p[3] << 24);
}

static int32_t read_s32_le(const uint8_t *p) {
    return (int32_t)read_u32_le(p);
}

/* Returns 1 on success, 0 on clean EOF/signal, -1 on error. */
static int read_exact(int fd, uint8_t *buf, size_t len) {
    size_t offset = 0;
    while (offset < len) {
        if (!g_running) {
            return 0;
        }
        ssize_t n = read(fd, buf + offset, len - offset);
        if (n == 0) {
            return 0;
        }
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        offset += (size_t)n;
    }
    return 1;
}

static int write_exact(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t offset = 0;
    int eagain_retries = 0;
    while (offset < len) {
        ssize_t n = write(fd, p + offset, len - offset);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            if ((errno == EAGAIN || errno == EWOULDBLOCK) && eagain_retries < 100 && g_running) {
                ++eagain_retries;
                usleep(100);
                continue;
            }
            return -1;
        }
        eagain_retries = 0;
        offset += (size_t)n;
    }
    return 0;
}

static int emit_event(int fd, uint16_t type, uint16_t code, int32_t value) {
    if (fd < 0) {
        return -1;
    }
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type;
    ev.code = code;
    ev.value = value;
    return write_exact(fd, &ev, sizeof(ev));
}

static int count_active_slots(void) {
    int count = 0;
    for (int i = 0; i < MAX_MT_SLOTS; ++i) {
        if (g_slot_active[i]) {
            ++count;
        }
    }
    return count;
}

static void release_touch_slots(void) {
    int fd = g_fds[DEV_TOUCH];
    int any_released = 0;
    if (fd >= 0) {
        for (int i = 0; i < MAX_MT_SLOTS; ++i) {
            if (g_slot_active[i]) {
                emit_event(fd, EV_ABS, ABS_MT_SLOT, i);
                emit_event(fd, EV_ABS, ABS_MT_TRACKING_ID, -1);
                g_slot_active[i] = 0;
                any_released = 1;
            }
        }
        if (any_released) {
            emit_event(fd, EV_KEY, BTN_TOUCH, 0);
            emit_event(fd, EV_SYN, SYN_REPORT, 0);
        }
    } else {
        memset(g_slot_active, 0, sizeof(g_slot_active));
    }
}

static void release_held_keys(void) {
    int fd = g_fds[DEV_KEYBOARD];
    int any_released = 0;
    if (fd >= 0) {
        for (int k = 0; k < MAX_TRACKED_KEYS; ++k) {
            if (g_held_keys[k]) {
                emit_event(fd, EV_KEY, (uint16_t)k, 0);
                g_held_keys[k] = 0;
                any_released = 1;
            }
        }
        if (any_released) {
            emit_event(fd, EV_SYN, SYN_REPORT, 0);
        }
    } else {
        memset(g_held_keys, 0, sizeof(g_held_keys));
    }
}

static void release_gamepad(void) {
    int fd = g_fds[DEV_GAMEPAD];
    if (fd < 0) {
        return;
    }
    static const int zero_axes[] = {
        ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ,
        ABS_GAS, ABS_BRAKE, ABS_HAT0X, ABS_HAT0Y
    };
    for (size_t i = 0; i < sizeof(zero_axes) / sizeof(zero_axes[0]); ++i) {
        emit_event(fd, EV_ABS, (uint16_t)zero_axes[i], 0);
    }
    static const int zero_btns[] = {
        BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST,
        BTN_TL, BTN_TR, BTN_TL2, BTN_TR2,
        BTN_SELECT, BTN_START, BTN_MODE,
        BTN_THUMBL, BTN_THUMBR
#ifdef BTN_DPAD_UP
        , BTN_DPAD_UP, BTN_DPAD_DOWN, BTN_DPAD_LEFT, BTN_DPAD_RIGHT
#endif
    };
    for (size_t i = 0; i < sizeof(zero_btns) / sizeof(zero_btns[0]); ++i) {
        emit_event(fd, EV_KEY, (uint16_t)zero_btns[i], 0);
    }
    emit_event(fd, EV_SYN, SYN_REPORT, 0);
}

static void release_all_inputs(void) {
    release_touch_slots();
    release_held_keys();
    release_gamepad();
}

static void destroy_device(uint8_t dev_type) {
    if (dev_type == 0 || dev_type >= DEV_SLOT_MAX) {
        return;
    }
    if (dev_type == DEV_TOUCH) {
        release_touch_slots();
    } else if (dev_type == DEV_KEYBOARD) {
        release_held_keys();
    } else if (dev_type == DEV_GAMEPAD) {
        release_gamepad();
    }

    int fd = g_fds[dev_type];
    if (fd >= 0) {
        (void)ioctl(fd, (ioctl_req_t)UI_DEV_DESTROY);
        close(fd);
        g_fds[dev_type] = -1;
    }
}

static void destroy_all_devices(void) {
    destroy_device(DEV_TOUCH);
    destroy_device(DEV_KEYBOARD);
    destroy_device(DEV_GAMEPAD);
}

static int set_bit_checked(int fd, unsigned long req, int bit) {
    if (ioctl(fd, (ioctl_req_t)req, bit) < 0) {
        return -1;
    }
    return 0;
}

static int open_uinput_node(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        fd = open("/dev/input/uinput", O_WRONLY | O_NONBLOCK);
    }
    if (fd < 0) {
        fd = open("/dev/uinput", O_WRONLY);
    }
    if (fd < 0) {
        fd = open("/dev/input/uinput", O_WRONLY);
    }
    return fd;
}

static int create_touch_device(int fd, uint16_t width, uint16_t height) {
    struct uinput_user_dev uidev;
    memset(&uidev, 0, sizeof(uidev));
    snprintf(uidev.name, UINPUT_MAX_NAME_SIZE, "SlamzyPortal-Touch");
    uidev.id.bustype = BUS_VIRTUAL;
    uidev.id.vendor  = 0x534C;
    uidev.id.product = 0x0001;
    uidev.id.version = 1;

    g_touch_width = (width > 1) ? (int)width : 1920;
    g_touch_height = (height > 1) ? (int)height : 1080;
    int max_x = g_touch_width - 1;
    int max_y = g_touch_height - 1;

    if (set_bit_checked(fd, UI_SET_EVBIT, EV_SYN) < 0 ||
        set_bit_checked(fd, UI_SET_EVBIT, EV_KEY) < 0 ||
        set_bit_checked(fd, UI_SET_EVBIT, EV_ABS) < 0 ||
        set_bit_checked(fd, UI_SET_KEYBIT, BTN_TOUCH) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_MT_SLOT) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_MT_TRACKING_ID) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_MT_POSITION_X) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_MT_POSITION_Y) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_MT_PRESSURE) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_X) < 0 ||
        set_bit_checked(fd, UI_SET_ABSBIT, ABS_Y) < 0) {
        return -1;
    }

#if defined(UI_SET_PROPBIT) && defined(INPUT_PROP_DIRECT)
    (void)ioctl(fd, (ioctl_req_t)UI_SET_PROPBIT, INPUT_PROP_DIRECT);
#endif

    uidev.absmin[ABS_MT_SLOT] = 0;
    uidev.absmax[ABS_MT_SLOT] = MAX_MT_SLOTS - 1;
    uidev.absmin[ABS_MT_TRACKING_ID] = 0;
    uidev.absmax[ABS_MT_TRACKING_ID] = 65535;
    uidev.absmin[ABS_MT_POSITION_X] = 0;
    uidev.absmax[ABS_MT_POSITION_X] = max_x;
    uidev.absmin[ABS_MT_POSITION_Y] = 0;
    uidev.absmax[ABS_MT_POSITION_Y] = max_y;
    uidev.absmin[ABS_MT_PRESSURE] = 0;
    uidev.absmax[ABS_MT_PRESSURE] = 255;
    uidev.absmin[ABS_X] = 0;
    uidev.absmax[ABS_X] = max_x;
    uidev.absmin[ABS_Y] = 0;
    uidev.absmax[ABS_Y] = max_y;

    if (write_exact(fd, &uidev, sizeof(uidev)) < 0) {
        return -1;
    }
    if (ioctl(fd, (ioctl_req_t)UI_DEV_CREATE) < 0) {
        return -1;
    }
    memset(g_slot_active, 0, sizeof(g_slot_active));
    return 0;
}

static int create_keyboard_device(int fd) {
    struct uinput_user_dev uidev;
    memset(&uidev, 0, sizeof(uidev));
    snprintf(uidev.name, UINPUT_MAX_NAME_SIZE, "SlamzyPortal-Keyboard");
    uidev.id.bustype = BUS_VIRTUAL;
    uidev.id.vendor  = 0x534C;
    uidev.id.product = 0x0002;
    uidev.id.version = 1;

    if (set_bit_checked(fd, UI_SET_EVBIT, EV_SYN) < 0 ||
        set_bit_checked(fd, UI_SET_EVBIT, EV_KEY) < 0) {
        return -1;
    }

    for (int key = 1; key <= 248; ++key) {
        (void)ioctl(fd, (ioctl_req_t)UI_SET_KEYBIT, key);
    }
#ifdef KEY_SELECT
    (void)ioctl(fd, (ioctl_req_t)UI_SET_KEYBIT, KEY_SELECT);
#endif

    if (write_exact(fd, &uidev, sizeof(uidev)) < 0) {
        return -1;
    }
    if (ioctl(fd, (ioctl_req_t)UI_DEV_CREATE) < 0) {
        return -1;
    }
    memset(g_held_keys, 0, sizeof(g_held_keys));
    return 0;
}

static int create_gamepad_device(int fd) {
    struct uinput_user_dev uidev;
    memset(&uidev, 0, sizeof(uidev));
    snprintf(uidev.name, UINPUT_MAX_NAME_SIZE, "SlamzyPortal-Gamepad");
    uidev.id.bustype = BUS_VIRTUAL;
    uidev.id.vendor  = 0x534C;
    uidev.id.product = 0x0003;
    uidev.id.version = 1;

    if (set_bit_checked(fd, UI_SET_EVBIT, EV_SYN) < 0 ||
        set_bit_checked(fd, UI_SET_EVBIT, EV_KEY) < 0 ||
        set_bit_checked(fd, UI_SET_EVBIT, EV_ABS) < 0) {
        return -1;
    }

    static const int gamepad_buttons[] = {
        BTN_A, BTN_B, BTN_C, BTN_X, BTN_Y, BTN_Z,
        BTN_TL, BTN_TR, BTN_TL2, BTN_TR2,
        BTN_SELECT, BTN_START, BTN_MODE,
        BTN_THUMBL, BTN_THUMBR
#ifdef BTN_DPAD_UP
        , BTN_DPAD_UP, BTN_DPAD_DOWN, BTN_DPAD_LEFT, BTN_DPAD_RIGHT
#endif
    };
    size_t btn_count = sizeof(gamepad_buttons) / sizeof(gamepad_buttons[0]);
    for (size_t i = 0; i < btn_count; ++i) {
        if (set_bit_checked(fd, UI_SET_KEYBIT, gamepad_buttons[i]) < 0) {
            return -1;
        }
    }

    static const int gamepad_axes[] = {
        ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ,
        ABS_GAS, ABS_BRAKE, ABS_HAT0X, ABS_HAT0Y
    };
    size_t axis_count = sizeof(gamepad_axes) / sizeof(gamepad_axes[0]);
    for (size_t i = 0; i < axis_count; ++i) {
        if (set_bit_checked(fd, UI_SET_ABSBIT, gamepad_axes[i]) < 0) {
            return -1;
        }
    }

    uidev.absmin[ABS_X] = -32768;  uidev.absmax[ABS_X] = 32767;
    uidev.absmin[ABS_Y] = -32768;  uidev.absmax[ABS_Y] = 32767;
    uidev.absmin[ABS_Z] = 0;       uidev.absmax[ABS_Z] = 32767;
    uidev.absmin[ABS_RX] = -32768; uidev.absmax[ABS_RX] = 32767;
    uidev.absmin[ABS_RY] = -32768; uidev.absmax[ABS_RY] = 32767;
    uidev.absmin[ABS_RZ] = 0;      uidev.absmax[ABS_RZ] = 32767;
    uidev.absmin[ABS_GAS] = 0;     uidev.absmax[ABS_GAS] = 255;
    uidev.absmin[ABS_BRAKE] = 0;   uidev.absmax[ABS_BRAKE] = 255;
    uidev.absmin[ABS_HAT0X] = -1;  uidev.absmax[ABS_HAT0X] = 1;
    uidev.absmin[ABS_HAT0Y] = -1;  uidev.absmax[ABS_HAT0Y] = 1;

    if (write_exact(fd, &uidev, sizeof(uidev)) < 0) {
        return -1;
    }
    if (ioctl(fd, (ioctl_req_t)UI_DEV_CREATE) < 0) {
        return -1;
    }
    return 0;
}

static int handle_create_device(uint8_t dev_type, uint16_t width, uint16_t height) {
    if (dev_type < DEV_TOUCH || dev_type > DEV_GAMEPAD) {
        fprintf(stderr, "slamzy_uinput: invalid deviceType %u\n", dev_type);
        return -1;
    }

    destroy_device(dev_type);

    int fd = open_uinput_node();
    if (fd < 0) {
        fprintf(stderr, "slamzy_uinput: open /dev/uinput failed: %s\n", strerror(errno));
        return -1;
    }

    int rc = -1;
    if (dev_type == DEV_TOUCH) {
        rc = create_touch_device(fd, width, height);
    } else if (dev_type == DEV_KEYBOARD) {
        rc = create_keyboard_device(fd);
    } else if (dev_type == DEV_GAMEPAD) {
        rc = create_gamepad_device(fd);
    }

    if (rc < 0) {
        fprintf(stderr, "slamzy_uinput: create device %u failed: %s\n", dev_type, strerror(errno));
        close(fd);
        return -1;
    }

    g_fds[dev_type] = fd;
    return 0;
}

static int handle_input_event(uint8_t dev_type, uint16_t type, uint16_t code, int32_t value) {
    if (dev_type == 0 || dev_type >= DEV_SLOT_MAX) {
        return -1;
    }
    int fd = g_fds[dev_type];
    if (fd < 0) {
        return -1;
    }

    if (dev_type == DEV_KEYBOARD && type == EV_KEY && code < MAX_TRACKED_KEYS) {
        g_held_keys[code] = (value != 0) ? 1 : 0;
    }

    if (emit_event(fd, type, code, value) < 0) {
        fprintf(stderr, "slamzy_uinput: write event failed: %s\n", strerror(errno));
        return -1;
    }
    return 0;
}

static int handle_touch_down_or_move(const uint8_t *payload) {
    int fd = g_fds[DEV_TOUCH];
    if (fd < 0) {
        return -1;
    }
    uint8_t slot = payload[0];
    if (slot >= MAX_MT_SLOTS) {
        return -1;
    }
    int32_t tracking_id = read_s32_le(payload + 1);
    int32_t x = read_s32_le(payload + 5);
    int32_t y = read_s32_le(payload + 9);
    uint16_t pressure = read_u16_le(payload + 13);

    int max_x = (g_touch_width > 1) ? (g_touch_width - 1) : 1919;
    int max_y = (g_touch_height > 1) ? (g_touch_height - 1) : 1079;
    if (x < 0) x = 0;
    if (x > max_x) x = max_x;
    if (y < 0) y = 0;
    if (y > max_y) y = max_y;
    if (pressure == 0) pressure = 1;
    if (pressure > 255) pressure = 255;
    if (tracking_id < 0) tracking_id = (int32_t)slot + 1;

    int had_active = count_active_slots() > 0;
    g_slot_active[slot] = 1;

    emit_event(fd, EV_ABS, ABS_MT_SLOT, (int32_t)slot);
    emit_event(fd, EV_ABS, ABS_MT_TRACKING_ID, tracking_id);
    emit_event(fd, EV_ABS, ABS_MT_POSITION_X, x);
    emit_event(fd, EV_ABS, ABS_MT_POSITION_Y, y);
    emit_event(fd, EV_ABS, ABS_MT_PRESSURE, (int32_t)pressure);
    if (!had_active) {
        emit_event(fd, EV_KEY, BTN_TOUCH, 1);
    }
    emit_event(fd, EV_SYN, SYN_REPORT, 0);
    return 0;
}

static int handle_touch_up(uint8_t slot) {
    int fd = g_fds[DEV_TOUCH];
    if (fd < 0 || slot >= MAX_MT_SLOTS) {
        return -1;
    }
    g_slot_active[slot] = 0;
    emit_event(fd, EV_ABS, ABS_MT_SLOT, (int32_t)slot);
    emit_event(fd, EV_ABS, ABS_MT_TRACKING_ID, -1);
    if (count_active_slots() == 0) {
        emit_event(fd, EV_KEY, BTN_TOUCH, 0);
    }
    emit_event(fd, EV_SYN, SYN_REPORT, 0);
    return 0;
}

static int handle_key_event(const uint8_t *payload) {
    int fd = g_fds[DEV_KEYBOARD];
    if (fd < 0) {
        return -1;
    }
    uint16_t key_code = read_u16_le(payload);
    uint8_t is_down = payload[2];
    if (key_code < MAX_TRACKED_KEYS) {
        g_held_keys[key_code] = (is_down != 0) ? 1 : 0;
    }
    emit_event(fd, EV_KEY, key_code, (is_down != 0) ? 1 : 0);
    emit_event(fd, EV_SYN, SYN_REPORT, 0);
    return 0;
}

static int handle_gamepad_event(const uint8_t *payload) {
    int fd = g_fds[DEV_GAMEPAD];
    if (fd < 0) {
        return -1;
    }
    int16_t lx = read_s16_le(payload);
    int16_t ly = read_s16_le(payload + 2);
    int16_t rx = read_s16_le(payload + 4);
    int16_t ry = read_s16_le(payload + 6);
    uint16_t lt = read_u16_le(payload + 8);
    uint16_t rt = read_u16_le(payload + 10);
    int8_t hx = (int8_t)payload[12];
    int8_t hy = (int8_t)payload[13];
    uint32_t buttons = read_u32_le(payload + 14);

    emit_event(fd, EV_ABS, ABS_X, lx);
    emit_event(fd, EV_ABS, ABS_Y, ly);
    emit_event(fd, EV_ABS, ABS_RX, rx);
    emit_event(fd, EV_ABS, ABS_RY, ry);
    emit_event(fd, EV_ABS, ABS_Z, (int32_t)lt);
    emit_event(fd, EV_ABS, ABS_RZ, (int32_t)rt);
    emit_event(fd, EV_ABS, ABS_HAT0X, hx);
    emit_event(fd, EV_ABS, ABS_HAT0Y, hy);

    emit_event(fd, EV_KEY, BTN_SOUTH,  (buttons & (1u << 0)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_EAST,   (buttons & (1u << 1)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_NORTH,  (buttons & (1u << 2)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_WEST,   (buttons & (1u << 3)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_TL,     (buttons & (1u << 4)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_TR,     (buttons & (1u << 5)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_TL2,    (buttons & (1u << 6)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_TR2,    (buttons & (1u << 7)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_SELECT, (buttons & (1u << 8)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_START,  (buttons & (1u << 9)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_THUMBL, (buttons & (1u << 10)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_THUMBR, (buttons & (1u << 11)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_MODE,   (buttons & (1u << 12)) ? 1 : 0);
#ifdef BTN_DPAD_UP
    emit_event(fd, EV_KEY, BTN_DPAD_UP,    (buttons & (1u << 13)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_DPAD_DOWN,  (buttons & (1u << 14)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_DPAD_LEFT,  (buttons & (1u << 15)) ? 1 : 0);
    emit_event(fd, EV_KEY, BTN_DPAD_RIGHT, (buttons & (1u << 16)) ? 1 : 0);
#endif
    emit_event(fd, EV_SYN, SYN_REPORT, 0);
    return 0;
}

int main(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_signal;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    uint8_t cmd = 0;
    while (g_running) {
        int r = read_exact(STDIN_FILENO, &cmd, 1);
        if (r <= 0) {
            break;
        }

        if (cmd == CMD_CREATE_DEVICE) {
            uint8_t payload[5];
            if (read_exact(STDIN_FILENO, payload, sizeof(payload)) <= 0) {
                break;
            }
            uint8_t dev_type = payload[0];
            uint16_t width = read_u16_le(payload + 1);
            uint16_t height = read_u16_le(payload + 3);
            (void)handle_create_device(dev_type, width, height);
        } else if (cmd == CMD_INPUT_EVENT) {
            uint8_t payload[9];
            if (read_exact(STDIN_FILENO, payload, sizeof(payload)) <= 0) {
                break;
            }
            uint8_t dev_type = payload[0];
            uint16_t type = read_u16_le(payload + 1);
            uint16_t code = read_u16_le(payload + 3);
            int32_t value = read_s32_le(payload + 5);
            (void)handle_input_event(dev_type, type, code, value);
        } else if (cmd == CMD_DESTROY_DEVICE) {
            uint8_t dev_type = 0;
            if (read_exact(STDIN_FILENO, &dev_type, 1) <= 0) {
                break;
            }
            destroy_device(dev_type);
        } else if (cmd == CMD_RELEASE_ALL) {
            release_all_inputs();
        } else if (cmd == CMD_TOUCH_DOWN || cmd == CMD_TOUCH_MOVE) {
            uint8_t payload[15];
            if (read_exact(STDIN_FILENO, payload, sizeof(payload)) <= 0) {
                break;
            }
            (void)handle_touch_down_or_move(payload);
        } else if (cmd == CMD_TOUCH_UP) {
            uint8_t slot = 0;
            if (read_exact(STDIN_FILENO, &slot, 1) <= 0) {
                break;
            }
            (void)handle_touch_up(slot);
        } else if (cmd == CMD_KEY_EVENT) {
            uint8_t payload[3];
            if (read_exact(STDIN_FILENO, payload, sizeof(payload)) <= 0) {
                break;
            }
            (void)handle_key_event(payload);
        } else if (cmd == CMD_GAMEPAD_EVENT) {
            uint8_t payload[18];
            if (read_exact(STDIN_FILENO, payload, sizeof(payload)) <= 0) {
                break;
            }
            (void)handle_gamepad_event(payload);
        } else if (cmd == CMD_SHUTDOWN) {
            destroy_all_devices();
            return 0;
        } else {
            fprintf(stderr, "slamzy_uinput: unknown command 0x%02x\n", cmd);
            break;
        }
    }

    destroy_all_devices();
    return 0;
}
