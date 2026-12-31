/*
 * SLAMZY PORTAL V0.1 — Standalone /dev/uinput Bridge Helper
 *
 * Portable C bridge invoked under root (`su`) by slamzy-node's InputInjector.
 * Reads little-endian binary frames from stdin and injects events into
 * virtual Linux /dev/uinput devices (Touch, Keyboard, Gamepad).
 *
 * NOTE: Intentionally NOT wired into Gradle (zero NDK requirement).
 * Compile externally for target architecture when deploying to a rooted Compute device:
 *   Android ARM64 (NDK clang):
 *     aarch64-linux-android29-clang -O2 -Wall -Wextra -static slamzy_uinput.c -o slamzy_uinput
 *   Linux host testing (gcc):
 *     gcc -O2 -Wall -Wextra slamzy_uinput.c -o slamzy_uinput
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
#define CMD_SHUTDOWN       0xFF

#define DEV_TOUCH    1
#define DEV_KEYBOARD 2
#define DEV_GAMEPAD  3
#define DEV_SLOT_MAX 4

static int g_fds[DEV_SLOT_MAX] = { -1, -1, -1, -1 };
static volatile sig_atomic_t g_running = 1;

static void handle_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static uint16_t read_u16_le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static int32_t read_s32_le(const uint8_t *p) {
    uint32_t u = (uint32_t)p[0]
               | ((uint32_t)p[1] << 8)
               | ((uint32_t)p[2] << 16)
               | ((uint32_t)p[3] << 24);
    return (int32_t)u;
}

/* Returns 1 on success, 0 on clean EOF, -1 on error. */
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

static void destroy_device(uint8_t dev_type) {
    if (dev_type == 0 || dev_type >= DEV_SLOT_MAX) {
        return;
    }
    int fd = g_fds[dev_type];
    if (fd >= 0) {
        ioctl(fd, UI_DEV_DESTROY);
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
    if (ioctl(fd, req, bit) < 0) {
        return -1;
    }
    return 0;
}

static int open_uinput_node(void) {
    int fd = open("/dev/uinput", O_WRONLY);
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

    int max_x = (width > 1) ? (int)(width - 1) : 1919;
    int max_y = (height > 1) ? (int)(height - 1) : 1079;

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
    ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT);
#endif

    uidev.absmin[ABS_MT_SLOT] = 0;
    uidev.absmax[ABS_MT_SLOT] = 9;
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
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        return -1;
    }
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
        ioctl(fd, UI_SET_KEYBIT, key);
    }
#ifdef KEY_SELECT
    ioctl(fd, UI_SET_KEYBIT, KEY_SELECT);
#endif

    if (write_exact(fd, &uidev, sizeof(uidev)) < 0) {
        return -1;
    }
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        return -1;
    }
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
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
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

    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = type;
    ev.code = code;
    ev.value = value;

    if (write_exact(fd, &ev, sizeof(ev)) < 0) {
        fprintf(stderr, "slamzy_uinput: write event failed: %s\n", strerror(errno));
        return -1;
    }
    return 0;
}

int main(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_signal;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);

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
            handle_create_device(dev_type, width, height);
        } else if (cmd == CMD_INPUT_EVENT) {
            uint8_t payload[9];
            if (read_exact(STDIN_FILENO, payload, sizeof(payload)) <= 0) {
                break;
            }
            uint8_t dev_type = payload[0];
            uint16_t type = read_u16_le(payload + 1);
            uint16_t code = read_u16_le(payload + 3);
            int32_t value = read_s32_le(payload + 5);
            handle_input_event(dev_type, type, code, value);
        } else if (cmd == CMD_DESTROY_DEVICE) {
            uint8_t dev_type = 0;
            if (read_exact(STDIN_FILENO, &dev_type, 1) <= 0) {
                break;
            }
            destroy_device(dev_type);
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
