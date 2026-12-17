# Car browser tests

Run the car page against a mock phone (`mock.py`, port 7777) in emulated car browsers.

## MCU1 (Tesla QtCarBrowser, WebKit 601)
QtWebKit 5.212 (WebKit 602) is the closest engine. Needs `libqt5webkit5-dev qtbase5-dev`.

    cd tools/car-tests/mcu1 && qmake -qt=qt5 && make
    (cd .. && python3 mock.py &) ; python3 mcu1_suite.py

The emulator turns a touch the page does not take (no preventDefault on touchstart) into mouse events, as Qt does
in the car. Not covered: the MJPEG picture (QtWebKit 5.212 does not show multipart MJPEG), the car's touchscreen
(it gives no two-finger moves), the car's Wi‑Fi, Tegra speed.

## MCU2/MCU3 (Chromium)
Google Chrome with the Tesla Chromium user agent, three car screens (Model S/X portrait, Model 3/Y landscape and half
screen), plus speed and memory with the CPU 4× slower. Needs `playwright` and Chrome.

    (cd .. && python3 mock.py &) ; python3 mcu2/mcu2_suite.py [quick]

## Everything
    ./run-all.sh          # QUICK=quick ./run-all.sh for one MCU2 screen and a 60 s memory run

The mock phone (`mock.py`) takes the car kind from the user agent like the phone, ends the picture stream when the
size changes, counts requests (`/_stats`), and can drop the socket (`/_drop`), go silent (`/_hang?on=1`), stall
the picture (`/_stall?s=6`) and reset (`/_reset`).
