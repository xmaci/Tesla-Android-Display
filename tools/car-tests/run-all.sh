#!/bin/bash
# All automatic test levels (see docs: TeslaDroid v2 — test plan). Exit code ≠ 0 if anything failed.
set -u -o pipefail
cd "$(dirname "$0")" || exit 1
fail=0
network_test() {
  if [[ ${TD_CI:-0} == 1 && ${GITHUB_ACTIONS:-} == true ]]; then
    sudo -n iptables -t nat -L OUTPUT >/dev/null || return 1
    sudo -n "$(command -v python3)" "$1"
  else
    python3 "$1"
  fi
}
suite() {
  local log=$1
  shift
  "$@" | tee "$log" || return 1
  grep -Eq '^SUMMARY [1-9][0-9]*/[1-9][0-9]* passed' "$log" && ! grep -q '^FAIL' "$log" &&
    awk '/^SUMMARY / {split($2,a,"/"); if(a[1]!=a[2])exit 1}' "$log"
}
step() { echo; echo "##### $1"; }
step "1 unit tests";   (cd ../../android && bash gradlew --offline -q testDebugUnitTest) || fail=1
step "2 ES5 check";    npx -y acorn@8 --ecma5 ../../web/car/app.js >/dev/null && echo OK || fail=1
restart() { pkill -9 -f '^python3 mock.py'; (python3 mock.py >/tmp/mock.out 2>&1 &); sleep 2; }
step "4 MCU1 (QtWebKit)"
[ -x mcu1/emu1 ] || (cd mcu1 && qmake -qt=qt5 >/dev/null && make -s >/dev/null) || exit 1
restart; (cd mcu1 && suite /tmp/mcu1.txt python3 mcu1_suite.py) || fail=1
step "4b MCU1: car woke before the hotspot (white page)"
restart; (cd mcu1 && python3 t_appcache.py) || fail=1
step "4c MCU1: leave → car sleeps → wakes on its own network → joins the hotspot"
(cd mcu1 && python3 t_wake.py) || fail=1
echo; echo "##### 4d MCU1: requests stuck on the car's mobile network after it joins the hotspot"
(cd mcu1 && network_test t_stuck.py) || fail=1
echo; echo "##### 4e MCU1: name lookups hang after the car changes network"
(cd mcu1 && network_test t_dns.py) || fail=1
step "4f MCU1 + MCU2: picture and connection under random faults"
for k in mcu1 mcu2; do suite /tmp/soak-$k.txt python3 t_soak.py $k ${SOAK_MIN:-2} || fail=1; done
step "4g picture frozen in the browser"
restart; suite /tmp/frozen.txt python3 t_frozen.py || fail=1
step "4h picture streams when the browser gives no connection back"
restart; suite /tmp/six.txt python3 t_six.py || fail=1
step "5 MCU2/3 (Chromium)"
restart; (cd mcu2 && suite /tmp/mcu2.txt python3 mcu2_suite.py ${QUICK:-}) || fail=1
pkill -9 -f '^python3 mock.py'
echo; [ $fail = 0 ] && echo "ALL GREEN" || echo "SOMETHING FAILED"; exit $fail
