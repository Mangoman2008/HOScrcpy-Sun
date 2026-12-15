/*
 * hos_input_agent.c
 * ---------------------------------------------------------------------------
 * 鸿蒙设备端「低延迟输入代理」验证版 —— 原创 clean-room 实现。
 *
 * 本文件只依据任务给出的协议事实自行编写，未访问、抓取或复制任何仓库代码。
 *
 * 协议（8 字节 little-endian 帧）:
 *   u8 cmd | u8 slot | u16 x | u16 y | u16 reserved(压力)
 *   cmd: 0x01 TOUCH_DOWN  0x02 TOUCH_UP  0x03 TOUCH_MOVE
 *        0x04 KEY(x = Linux 键码)  0x80 PING  0x20 GET_INFO
 *   应答: PING -> 8 字节 0x81 PONG
 *         GET_INFO -> [0x20, mode, fdValid, 0,0,0,0,0]  (mode 0 = uinput)
 *   坐标归一化 0..65535，uinput ABS 范围同样设 0..65535。
 *
 * 合规红线（务必保持）:
 *   - 只实现 0x01 / 0x02 / 0x03 / 0x04 / 0x80 / 0x20；
 *     PIN_CODE(0x05) / SET_PROP(0x10) / OPEN_EVENT(0x11) 明确不实现，收到一律忽略。
 *   - 绝不打开 /dev/input/event*（本文件只 open /dev/uinput 与 /dev/input/uinput）。
 *   - 创建 uinput 设备时不设置 INPUT_PROP_DIRECT（属性位保持为 0）。
 *     若真机联调发现设备被当作触摸板，属人工决策项，见 README。
 *   - 所有日志走 stderr；stdout 不输出任何内容。
 *
 * 行为: 监听 127.0.0.1:8711（可改），SO_REUSEADDR，单客户端
 *       （新连接会取代旧连接），逐帧分发。
 * ---------------------------------------------------------------------------
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <stdint.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <unistd.h>
#include <getopt.h>
#include <sys/types.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/ioctl.h>
#include <sys/time.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <linux/uinput.h>
#include <linux/input.h>

/* ------------------------------- 协议常量 -------------------------------- */

#define CMD_TOUCH_DOWN   0x01u
#define CMD_TOUCH_UP     0x02u
#define CMD_TOUCH_MOVE   0x03u
#define CMD_KEY          0x04u
#define CMD_PING         0x80u
#define CMD_GET_INFO     0x20u
#define RSP_PONG         0x81u

#define MODE_UINPUT      0x00u   /* GET_INFO mode 字节: 0 = uinput */

#define FRAME_LEN        8u

#define DEFAULT_HOST     "127.0.0.1"
#define DEFAULT_PORT     8711

#define MAX_SLOTS        10      /* ABS_MT_SLOT 0..9 */
#define ABS_RANGE_MAX    65535   /* 坐标 / 压力归一化上限 */

#define DEFAULT_PRESSURE     50  /* 压力缺省(reserved == 0 时) */
#define DEFAULT_TOUCH_MAJOR  80  /* ABS_MT_TOUCH_MAJOR 缺省值 */
#define KEY_CODE_MAX         255 /* 使能的键盘键码上界(0x100 起为 BTN_* 区) */

/* ------------------------------- 全局状态 -------------------------------- */

static int g_verbose = 1;                 /* -q 关闭；默认开，输出到 stderr */
static int g_uinput_fd = -1;              /* uinput 设备 fd，-1 表示无效 */
static int g_uinput_created = 0;
static volatile sig_atomic_t g_quit = 0;

static int     g_slot_active[MAX_SLOTS];  /* 槽位是否有按下手指 */
static int32_t g_tracking[MAX_SLOTS];     /* 槽位当前 tracking id */
static uint32_t g_next_tracking = 1;      /* 递增 tracking id 分配器 */

/* ------------------------------- 日志工具 -------------------------------- */

static void logmsg(const char *fmt, ...)
{
    va_list ap;

    if (!g_verbose)
        return;

    va_start(ap, fmt);
    fprintf(stderr, "[hos-input-agent] ");
    vfprintf(stderr, fmt, ap);
    fprintf(stderr, "\n");
    va_end(ap);
    fflush(stderr);
}

/* ------------------------------ 帧编解码 --------------------------------- */

typedef struct {
    uint8_t  cmd;
    uint8_t  slot;
    uint16_t x;
    uint16_t y;
    uint16_t pressure;   /* 协议里的 reserved 字段 = 压力 */
} input_frame;

static void frame_decode(const uint8_t buf[FRAME_LEN], input_frame *f)
{
    f->cmd      = buf[0];
    f->slot     = buf[1];
    f->x        = (uint16_t)(buf[2] | ((uint16_t)buf[3] << 8));
    f->y        = (uint16_t)(buf[4] | ((uint16_t)buf[5] << 8));
    f->pressure = (uint16_t)(buf[6] | ((uint16_t)buf[7] << 8));
}

static void frame_encode(const input_frame *f, uint8_t buf[FRAME_LEN])
{
    buf[0] = f->cmd;
    buf[1] = f->slot;
    buf[2] = (uint8_t)(f->x & 0xffu);
    buf[3] = (uint8_t)((f->x >> 8) & 0xffu);
    buf[4] = (uint8_t)(f->y & 0xffu);
    buf[5] = (uint8_t)((f->y >> 8) & 0xffu);
    buf[6] = (uint8_t)(f->pressure & 0xffu);
    buf[7] = (uint8_t)((f->pressure >> 8) & 0xffu);
}

/* ---------------------------- 读写全量辅助 ------------------------------- */

/* 返回 1 = 成功, 0 = 对端关闭, -1 = 出错/超时 */
static int read_full(int fd, uint8_t *buf, size_t want)
{
    size_t got = 0;

    while (got < want) {
        ssize_t r = read(fd, buf + got, want - got);
        if (r == 0)
            return 0;                       /* EOF */
        if (r < 0) {
            if (errno == EINTR)
                continue;
            return -1;
        }
        got += (size_t)r;
    }
    return 1;
}

/* 返回 1 = 成功, -1 = 出错 */
static int write_full(int fd, const uint8_t *buf, size_t want)
{
    size_t put = 0;

    while (put < want) {
        ssize_t r = write(fd, buf + put, want - put);
        if (r < 0) {
            if (errno == EINTR)
                continue;
            return -1;
        }
        put += (size_t)r;
    }
    return 1;
}

/* ------------------------------ uinput 设备 ------------------------------- */

static int uinput_open(void)
{
    /* 合规: 只允许这两个 uinput 字符设备，绝不打开 /dev/input/event* */
    static const char *paths[] = { "/dev/uinput", "/dev/input/uinput", NULL };
    int i, fd;

    for (i = 0; paths[i] != NULL; i++) {
        fd = open(paths[i], O_WRONLY | O_NONBLOCK);
        if (fd >= 0) {
            logmsg("uinput: opened %s (fd=%d)", paths[i], fd);
            return fd;
        }
        logmsg("uinput: open %s failed: %s", paths[i], strerror(errno));
    }
    return -1;
}

static void uinput_set_abs(struct uinput_user_dev *udev, int code,
                           int min, int max)
{
    udev->absmin[code]  = min;
    udev->absmax[code]  = max;
    udev->absfuzz[code] = 0;
    udev->absflat[code] = 0;
}

static int uinput_create(void)
{
    struct uinput_user_dev udev;
    int fd, k;

    fd = uinput_open();
    if (fd < 0)
        return -1;

    if (ioctl(fd, UI_SET_EVBIT, EV_KEY) < 0)
        goto fail;
    if (ioctl(fd, UI_SET_EVBIT, EV_ABS) < 0)
        goto fail;

    /* 抬起/按下标志键 */
    if (ioctl(fd, UI_SET_KEYBIT, BTN_TOUCH) < 0)
        goto fail;

    /* KEY cmd 支持的 Linux 键码 1..255（0x100 起是 BTN_* 区，刻意不开） */
    for (k = 1; k <= KEY_CODE_MAX; k++) {
        if (ioctl(fd, UI_SET_KEYBIT, k) < 0) {
            logmsg("uinput: UI_SET_KEYBIT %d failed: %s", k, strerror(errno));
            break;
        }
    }

    /* 标准多点触控 ABS 通道 */
    if (ioctl(fd, UI_SET_ABSBIT, ABS_MT_SLOT) < 0)        goto fail;
    if (ioctl(fd, UI_SET_ABSBIT, ABS_MT_TRACKING_ID) < 0) goto fail;
    if (ioctl(fd, UI_SET_ABSBIT, ABS_MT_POSITION_X) < 0)  goto fail;
    if (ioctl(fd, UI_SET_ABSBIT, ABS_MT_POSITION_Y) < 0)  goto fail;
    if (ioctl(fd, UI_SET_ABSBIT, ABS_MT_PRESSURE) < 0)    goto fail;
    if (ioctl(fd, UI_SET_ABSBIT, ABS_MT_TOUCH_MAJOR) < 0) goto fail;

    memset(&udev, 0, sizeof(udev));
    snprintf(udev.name, UINPUT_MAX_NAME_SIZE, "hos-input-agent virtual touchscreen");
    udev.id.bustype = BUS_VIRTUAL;
    udev.id.vendor  = 0x1234;
    udev.id.product = 0x5678;
    udev.id.version = 1;

    uinput_set_abs(&udev, ABS_MT_SLOT,        0, MAX_SLOTS - 1);
    uinput_set_abs(&udev, ABS_MT_TRACKING_ID, 0, ABS_RANGE_MAX);
    uinput_set_abs(&udev, ABS_MT_POSITION_X,  0, ABS_RANGE_MAX);
    uinput_set_abs(&udev, ABS_MT_POSITION_Y,  0, ABS_RANGE_MAX);
    uinput_set_abs(&udev, ABS_MT_PRESSURE,    0, ABS_RANGE_MAX);
    uinput_set_abs(&udev, ABS_MT_TOUCH_MAJOR, 0, ABS_RANGE_MAX);

    /*
     * 合规: 不调用 UI_SET_PROPBIT(INPUT_PROP_DIRECT)。
     * 属性位保持为 0 —— 若真机表现成触摸板，交由人工决策(见 README)。
     */

    if (write(fd, &udev, sizeof(udev)) != (ssize_t)sizeof(udev)) {
        logmsg("uinput: write uinput_user_dev failed: %s", strerror(errno));
        goto fail;
    }
    if (ioctl(fd, UI_DEV_CREATE) < 0) {
        logmsg("uinput: UI_DEV_CREATE failed: %s", strerror(errno));
        goto fail;
    }

    /* 给内核一点时间完成设备注册，避免开局事件被丢 */
    usleep(100 * 1000);

    logmsg("uinput: device created (slots=0..%d, abs=0..%d, direct-prop bit not set)",
           MAX_SLOTS - 1, ABS_RANGE_MAX);
    return fd;

fail:
    logmsg("uinput: setup failed: %s", strerror(errno));
    close(fd);
    return -1;
}

static void uinput_destroy(void)
{
    if (g_uinput_fd >= 0) {
        if (g_uinput_created)
            ioctl(g_uinput_fd, UI_DEV_DESTROY);
        close(g_uinput_fd);
        g_uinput_fd = -1;
    }
}

/* ------------------------------ 事件投递 --------------------------------- */

static void emit(uint16_t type, uint16_t code, int32_t value)
{
    struct input_event ie;

    if (g_uinput_fd < 0) {
        logmsg("emit: uinput fd invalid, drop type=0x%x code=0x%x val=%d",
               type, code, value);
        return;
    }

    memset(&ie, 0, sizeof(ie));
    gettimeofday(&ie.time, NULL);
    ie.type  = type;
    ie.code  = code;
    ie.value = value;

    if (write(g_uinput_fd, &ie, sizeof(ie)) != (ssize_t)sizeof(ie))
        logmsg("emit: write input_event failed: %s", strerror(errno));
}

static void syn_report(void)
{
    emit(EV_SYN, SYN_REPORT, 0);
}

static int clamp_slot(uint8_t slot)
{
    if (slot >= MAX_SLOTS) {
        logmsg("slot %u out of range 0..%d, fallback to 0",
               (unsigned)slot, MAX_SLOTS - 1);
        return 0;
    }
    return (int)slot;
}

/* --------------------------- 六类帧的处理 -------------------------------- */

static void touch_down(const input_frame *f)
{
    int slot = clamp_slot(f->slot);
    uint16_t press = (f->pressure != 0) ? f->pressure : DEFAULT_PRESSURE;

    g_tracking[slot]   = (int32_t)g_next_tracking++;
    if (g_next_tracking > 0x7fff0000u)
        g_next_tracking = 1;
    g_slot_active[slot] = 1;

    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, g_tracking[slot]);
    emit(EV_ABS, ABS_MT_POSITION_X, (int32_t)f->x);
    emit(EV_ABS, ABS_MT_POSITION_Y, (int32_t)f->y);
    emit(EV_ABS, ABS_MT_PRESSURE, (int32_t)press);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, DEFAULT_TOUCH_MAJOR);
    emit(EV_KEY, BTN_TOUCH, 1);
    syn_report();

    logmsg("DOWN slot=%d id=%d x=%u y=%u p=%u",
           slot, g_tracking[slot], (unsigned)f->x, (unsigned)f->y, press);
}

static void touch_up(const input_frame *f)
{
    int slot = clamp_slot(f->slot);
    int any_active = 0, i;

    g_slot_active[slot] = 0;
    g_tracking[slot]    = -1;
    for (i = 0; i < MAX_SLOTS; i++) {
        if (g_slot_active[i]) {
            any_active = 1;
            break;
        }
    }

    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_TRACKING_ID, -1);
    emit(EV_ABS, ABS_MT_PRESSURE, 0);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, 0);
    /* 还有其它手指按着时不能释放 BTN_TOUCH，否则系统当作全部抬起 */
    if (!any_active)
        emit(EV_KEY, BTN_TOUCH, 0);
    syn_report();

    logmsg("UP slot=%d", slot);
}

static void touch_move(const input_frame *f)
{
    int slot = clamp_slot(f->slot);
    uint16_t press = (f->pressure != 0) ? f->pressure : DEFAULT_PRESSURE;

    emit(EV_ABS, ABS_MT_SLOT, slot);
    emit(EV_ABS, ABS_MT_POSITION_X, (int32_t)f->x);
    emit(EV_ABS, ABS_MT_POSITION_Y, (int32_t)f->y);
    emit(EV_ABS, ABS_MT_PRESSURE, (int32_t)press);
    emit(EV_ABS, ABS_MT_TOUCH_MAJOR, DEFAULT_TOUCH_MAJOR);
    syn_report();

    logmsg("MOVE slot=%d x=%u y=%u p=%u",
           slot, (unsigned)f->x, (unsigned)f->y, press);
}

static void send_key(const input_frame *f)
{
    uint16_t code = f->x;   /* KEY: x = Linux 键码 */

    if (code == 0 || code > KEY_CODE_MAX)
        logmsg("KEY code=%u outside enabled range 1..%d (kernel may drop it)",
               (unsigned)code, KEY_CODE_MAX);

    emit(EV_KEY, code, 1);  /* down */
    syn_report();           /* 先同步一次：部分输入消费端会把同一 SYN 内的 down+up 合并丢掉 */
    emit(EV_KEY, code, 0);  /* up   */
    syn_report();

    logmsg("KEY code=%u down+up", (unsigned)code);
}

/* ------------------------------ 帧分发 ----------------------------------- */

/* verbose 时把原始帧按 hex 打到 stderr（同时用到 frame_encode 保持编解码对称） */
static void log_frame(const char *tag, const input_frame *f)
{
    uint8_t buf[FRAME_LEN];
    char hex[3 * FRAME_LEN + 1];
    int i;

    if (!g_verbose)
        return;

    frame_encode(f, buf);
    for (i = 0; i < (int)FRAME_LEN; i++)
        sprintf(hex + 3 * i, "%02x ", buf[i]);
    hex[3 * FRAME_LEN - 1] = '\0';
    logmsg("%s %s", tag, hex);
}

static void handle_frame(int client_fd, const uint8_t buf[FRAME_LEN])
{
    input_frame f;
    uint8_t rsp[FRAME_LEN];

    frame_decode(buf, &f);
    log_frame("rx", &f);

    switch (f.cmd) {
    case CMD_TOUCH_DOWN:
        touch_down(&f);
        break;
    case CMD_TOUCH_UP:
        touch_up(&f);
        break;
    case CMD_TOUCH_MOVE:
        touch_move(&f);
        break;
    case CMD_KEY:
        send_key(&f);
        break;
    case CMD_PING:
        memset(rsp, 0, sizeof(rsp));
        rsp[0] = RSP_PONG;
        if (write_full(client_fd, rsp, FRAME_LEN) < 0)
            logmsg("PING: reply failed: %s", strerror(errno));
        else
            logmsg("PING -> PONG");
        break;
    case CMD_GET_INFO:
        memset(rsp, 0, sizeof(rsp));
        rsp[0] = CMD_GET_INFO;
        rsp[1] = (uint8_t)MODE_UINPUT;                   /* mode: 0 = uinput */
        rsp[2] = (uint8_t)(g_uinput_fd >= 0 ? 1 : 0);    /* fdValid          */
        if (write_full(client_fd, rsp, FRAME_LEN) < 0)
            logmsg("GET_INFO: reply failed: %s", strerror(errno));
        else
            logmsg("GET_INFO -> mode=%d fdValid=%d",
                   MODE_UINPUT, g_uinput_fd >= 0 ? 1 : 0);
        break;
    default:
        /*
         * 合规: 只实现 0x01/0x02/0x03/0x04/0x80/0x20。
         * PIN_CODE(0x05)、SET_PROP(0x10)、OPEN_EVENT(0x11) 及其它未知命令
         * 一律忽略（不解析、不执行、不回包）。
         */
        logmsg("unsupported cmd 0x%02x ignored (only 0x01-0x04,0x20,0x80 defined)",
               f.cmd);
        break;
    }
}

/* ------------------------------ TCP 服务 --------------------------------- */

static int create_listener(const char *host, int port)
{
    struct sockaddr_in addr;
    int fd, one = 1;

    fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) {
        logmsg("socket: %s", strerror(errno));
        return -1;
    }
    if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one)) < 0)
        logmsg("setsockopt SO_REUSEADDR: %s", strerror(errno));

    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port   = htons((uint16_t)port);
    if (inet_pton(AF_INET, host, &addr.sin_addr) != 1) {
        logmsg("invalid bind host: %s", host);
        close(fd);
        return -1;
    }

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        logmsg("bind %s:%d: %s", host, port, strerror(errno));
        close(fd);
        return -1;
    }
    if (listen(fd, 4) < 0) {
        logmsg("listen: %s", strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

static void tune_client_socket(int fd)
{
    struct timeval tv;
    int one = 1;

    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    setsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &one, sizeof(one));
    tv.tv_sec  = 2;      /* 半开连接兜底：2s 无数据读超时 */
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
}

/* 单客户端 select 事件循环：新连接会顶掉旧连接 */
static void serve(int listen_fd)
{
    int client_fd = -1;

    while (!g_quit) {
        fd_set rfds;
        int nfds = listen_fd, rc;

        FD_ZERO(&rfds);
        FD_SET(listen_fd, &rfds);
        if (client_fd >= 0) {
            FD_SET(client_fd, &rfds);
            if (client_fd > nfds)
                nfds = client_fd;
        }

        rc = select(nfds + 1, &rfds, NULL, NULL, NULL);
        if (rc < 0) {
            if (errno == EINTR)
                continue;
            logmsg("select: %s", strerror(errno));
            break;
        }

        if (FD_ISSET(listen_fd, &rfds)) {
            struct sockaddr_in ca;
            socklen_t calen = sizeof(ca);
            int cfd = accept(listen_fd, (struct sockaddr *)&ca, &calen);

            if (cfd < 0) {
                if (errno != EINTR)
                    logmsg("accept: %s", strerror(errno));
                continue;
            }
            if (client_fd >= 0) {
                logmsg("client superseded by new connection");
                close(client_fd);
            }
            client_fd = cfd;
            tune_client_socket(client_fd);
            logmsg("client connected (single-client mode)");
            continue;   /* 重建 fd_set，避免复用已关闭 fd 的旧事件 */
        }

        if (client_fd >= 0 && FD_ISSET(client_fd, &rfds)) {
            uint8_t buf[FRAME_LEN];
            int r = read_full(client_fd, buf, FRAME_LEN);

            if (r == 1) {
                handle_frame(client_fd, buf);
            } else if (r == 0) {
                logmsg("client disconnected (eof)");
                close(client_fd);
                client_fd = -1;
            } else {
                logmsg("client read error/timeout: %s", strerror(errno));
                close(client_fd);
                client_fd = -1;
            }
        }
    }

    if (client_fd >= 0)
        close(client_fd);
}

/* ------------------------------ 信号处理 --------------------------------- */

static void on_signal(int sig)
{
    (void)sig;
    g_quit = 1;
}

/* -------------------------------- main ----------------------------------- */

static void usage(const char *prog)
{
    fprintf(stderr,
            "usage: %s [-a bind_host] [-p port] [-q|-v] [-h]\n"
            "  -a  bind address (default %s)\n"
            "  -p  tcp port     (default %d)\n"
            "  -q  quiet (no stderr logging)\n"
            "  -v  verbose logging to stderr (default)\n",
            prog, DEFAULT_HOST, DEFAULT_PORT);
}

int main(int argc, char **argv)
{
    const char *host = DEFAULT_HOST;
    int port = DEFAULT_PORT;
    int listen_fd, opt;

    while ((opt = getopt(argc, argv, "a:p:qvh")) != -1) {
        switch (opt) {
        case 'a':
            host = optarg;
            break;
        case 'p':
            port = atoi(optarg);
            break;
        case 'q':
            g_verbose = 0;
            break;
        case 'v':
            g_verbose = 1;
            break;
        case 'h':
        default:
            usage(argv[0]);
            return (opt == 'h') ? 0 : 1;
        }
    }
    if (port <= 0 || port > 65535) {
        fprintf(stderr, "invalid port: %d\n", port);
        return 1;
    }

    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    memset(g_slot_active, 0, sizeof(g_slot_active));
    memset(g_tracking, 0xff, sizeof(g_tracking));   /* -1 = 无 finger */

    g_uinput_fd = uinput_create();
    if (g_uinput_fd >= 0)
        g_uinput_created = 1;
    else
        logmsg("uinput unavailable; agent still serves frames, fdValid=0 "
               "(check /dev/uinput permission for this user)");

    listen_fd = create_listener(host, port);
    if (listen_fd < 0) {
        uinput_destroy();
        return 1;
    }

    logmsg("listening on %s:%d (8-byte little-endian frames, single client)",
           host, port);

    serve(listen_fd);

    close(listen_fd);
    uinput_destroy();
    logmsg("shutdown clean");
    return 0;
}
