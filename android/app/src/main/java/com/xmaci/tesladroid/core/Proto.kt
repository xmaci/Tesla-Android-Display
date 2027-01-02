package com.xmaci.tesladroid.core

/**
 * The two protocols of TeslaDroid v2, in one place.
 *
 * 1. App ↔ helper (127.0.0.1:[HELPER_PORT]). The first line of every connection is
 *    "<token> <command> [args]". Commands: [Cmd]. A "screen" connection then stays open:
 *    app → helper lines ([Scr]), helper → app 16-byte headers ([TYPE_FRAME], [TYPE_TEXT]) + body.
 *
 * 2. Phone ↔ car page (WebSocket /ws, text messages "<type> <args…>", space separated). The page opens with
 *    "hello <PAGE_PROTO> <area w> <area h> <dpr> <size> <scale> <fit 1|0> <ua>"; the phone answers
 *    "ver <app version>" and "top <pkg|->", then "st <json>" every 2 s (its heartbeat). Message types:
 *    [Car]. The picture itself goes over HTTP (/mjpeg) in V1.
 */
object Proto {
    const val HELPER_PORT = 7790
    /** Helper versions 100+ are v2 helpers (v1 helpers were 1…3x). */
    const val HELPER_VERSION = 113
    const val PAGE_PROTO = 2

    const val TYPE_FRAME = 1     // a = width, b = height, len = w*h*4, RGBA rows without padding
    const val TYPE_TEXT = 2      // a = length; UTF-8 line

    object Cmd {
        const val HELLO = "hello"        // → "TDHELPER v=<n> uid=<uid> pid=<pid>"
        const val QUIT = "quit"
        const val UPGRADE = "upgrade"    // upgrade <apk path>: start the helper from that APK, which takes over
        const val HOTSPOT = "hotspot"    // hotspot on <2|5> | hotspot off
        const val RESTORE = "restore"    // put back every phone setting TeslaDroid changed (journal)
        const val SCREEN = "screen"      // screen <w> <h> <dpi> <fps>: the car screen, keeps the socket
        const val LOG = "log"            // log: the helper's last lines
        const val IFACES = "ifaces"      // → ip -4 -o addr lines, "##", default route lines (v111)
        const val SWEEP = "sweep"        // sweep <iface> → ping every address of that network, then its neighbours (v108)
        const val CLIENTS = "clients"    // → neighbours the phone sees ("ip neigh"), lines joined by | (v106)
        const val AP_INFO = "apinfo"     // → "ssid=<name> band=<1 2.4|2 5|…> sec=<n>" (v101)
    }

    object Scr {
        const val TOUCH = "t"            // t <d|m|u> <x> <y>        (display px)
        const val MULTI = "mt"           // mt <pd|m|pu> <idx> <x0> <y0> <x1> <y1>
        const val KEY = "k"              // k <back|home|recents>
        const val LAUNCH = "launch"      // launch <pkg/cls>
        const val SIZE = "size"          // size <w> <h> <dpi>
        const val FPS = "fps"            // fps <frames per second, e.g. 7.5>; the helper picks them evenly (v113); it says "src <fps of the app> <k>"
        const val DIM = "dim"            // dim <on|off>: phone locked with the power key → wake (stays locked), darkest
        const val CLOSE = "close"        // close <pkg>
        const val ZOOM = "zoom"          // zoom <in|out>: a whole two-finger pinch made by the helper (v103)
    }

    object Car {
        const val PORTS = "ports"        // phone → page: ports 7778 8080 …: more ports for picture streams
        // page → phone
        const val HELLO = "hello"        // hello <proto> <w> <h> <dpr> <size xs|s|m|f> <scale s|m|l> <fit 1|0> <shape 1|0> <ua…>
        const val AREA = "area"          // area <w> <h> <size> <scale> <fit> <shape 1|0>: browser area or car settings changed
        const val WIDE = "wide"          // wide: the dock's 16:9 button (video app on top)
        const val ZOOM = "zoom"          // zoom <in|out>: the dock's zoom buttons (maps)
        const val HOME = "home"          // home <all|recents> <s|m|l>: the Android app screen (CarHomeActivity) on the car screen
        const val MENU = "menu"          // menu <android|page> <s|m|l>: which app menu the car uses (android = also when the screen is empty)
        const val TOUCH = "t"            // t <d|m|u> <x 0..1> <y 0..1>
        const val MULTI = "mt"           // mt <pd|m|pu> <idx> <x0> <y0> <x1> <y1>   (0..1)
        const val KEY = "k"              // k <back|home|recents>
        const val LAUNCH = "launch"      // launch <pkg/cls>
        const val LOAD = "load"          // load <ms>: how late the page's timers fire (MCU1 pacing)
        const val LOG = "lg"             // lg <text>: into the black box
        const val PING = "p"            // p: the page lives; MCU1 about every 0.3 s, no pictures are sent while it is late
        const val REPORT = "report"      // save a report on the phone
        // phone → page
        const val VER = "ver"            // ver <versionName>
        const val STATE = "st"           // st <json>: frame size, fps, screen status
        const val TOP = "top"            // top <pkg|->: app on the car screen (- = none: show the menu)
        const val SHAPE = "sh"           // sh <fixed|tall|wide> <video 1|0>: car-screen shape by app (MCU1)
        const val MSIZE = "msize"        // msize <l|m|s>: tile size picked on the phone's app screen
        const val APPS = "apps"          // apps: favourites/recents changed, reload /panel
        const val NOTE = "note"          // note <text>: one line for the driver
    }
}
