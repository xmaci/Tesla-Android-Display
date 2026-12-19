#!/bin/bash
# All automatic test levels (see docs: TeslaDroid v2 — test plan). Exit code ≠ 0 if anything failed.
set -u; cd "$(dirname "$0")"; fail=0
step() { echo; echo "##### $1"; }
step "1 unit tests";   (cd ../../android && ./gradlew --offline -q testDebugUnitTest) || fail=1
step "2 ES5 check";    npx -y acorn@8 --ecma5 ../../web/car/app.js >/dev/null && echo OK || fail=1
restart() { pkill -9 -f '^python3 mock.py'; (python3 mock.py >/tmp/mock.out 2>&1 &); sleep 2; }
step "4 MCU1 (QtWebKit)"
[ -x mcu1/emu1 ] || (cd mcu1 && qmake -qt=qt5 >/dev/null && make -s >/dev/null)
restart; (cd mcu1 && python3 mcu1_suite.py) | tee /tmp/mcu1.txt | grep -E "^FAIL|SUMMARY"; grep -q "^FAIL" /tmp/mcu1.txt && fail=1
step "4b MCU1: car woke before the hotspot (white page)"
restart; (cd mcu1 && python3 t_appcache.py) || fail=1
step "4c MCU1: leave → car sleeps → wakes on its own network → joins the hotspot"
(cd mcu1 && python3 t_wake.py) || fail=1
echo; echo "##### 4d MCU1: requests stuck on the car's mobile network after it joins the hotspot"
(cd mcu1 && python3 t_stuck.py) || fail=1
echo; echo "##### 4e MCU1: name lookups hang after the car changes network"
(cd mcu1 && python3 t_dns.py) || fail=1
step "5 MCU2/3 (Chromium)"
restart; (cd mcu2 && python3 mcu2_suite.py ${QUICK:-}) | tee /tmp/mcu2.txt | grep -E "^FAIL|SUMMARY"; grep -q "^FAIL" /tmp/mcu2.txt && fail=1
pkill -9 -f '^python3 mock.py'
echo; [ $fail = 0 ] && echo "ALL GREEN" || echo "SOMETHING FAILED"; exit $fail
