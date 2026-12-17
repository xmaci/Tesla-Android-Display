# Car browser tests

Run the car page against a mock phone (`mock.py`, port 7777) in emulated car browsers.

## MCU1 (Tesla QtCarBrowser, WebKit 601)
QtWebKit 5.212 (WebKit 602) is the closest engine. Needs `libqt5webkit5-dev qtbase5-dev`.

    cd tools/car-tests/mcu1 && qmake -qt=qt5 && make
    (cd .. && python3 mock.py &) ; python3 mcu1_suite.py

The emulator turns a touch the page does not take (no preventDefault on touchstart) into mouse events, as Qt does
in the car. Not covered: the MJPEG picture (QtWebKit 5.212 does not show multipart MJPEG), the car's touchscreen
(it gives no two-finger moves), the car's Wi‑Fi, Tegra speed.
