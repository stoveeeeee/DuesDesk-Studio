#!/usr/bin/env bash
# Runs DuesDesk for development against throwaway copies of the demo chapter. Never touches the treasurer's data file.
#   start [port] [--keep]   compile, then start the app (default port 8790). Fresh demo data unless --keep.
#   stop [port|all]         stop only what this script started
#   unit [TestClass,...]    unit tests, failures only
#   e2e [spec ...]          Playwright: each spec and theme on its own app and data, in parallel; failures only
#   shot <path> <out.png> [light|dark] [WxH] [desktop]   screenshot a page of the app on port 8790
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
APP="$REPO/DuesDesK-main"
WORK="${DUESDESK_WORK:-${TMPDIR:-/tmp}/duesdesk-dev-$(id -u)}"
mkdir -p "$WORK"

# The project needs Java 25; a machine's default is often older.
if ! "${JAVA_HOME:-/nonexistent}/bin/java" -version 2>&1 | grep -q 'version "25'; then
    for home in /usr/lib/jvm/java-25-openjdk* /usr/lib/jvm/*25* /Library/Java/JavaVirtualMachines/*25*/Contents/Home; do
        if [ -x "$home/bin/javac" ]; then export JAVA_HOME="$home"; break; fi
    done
fi

compile() { # Also copies templates to target/classes, which is what a running app serves.
    (cd "$APP" && mvn -q compile 2>&1 | grep -E '^\[ERROR\]|BUILD' | head -30 >&2 || true; exit "${PIPESTATUS[0]}")
    if [ ! -s "$WORK/classpath" ] || [ "$APP/pom.xml" -nt "$WORK/classpath" ]; then
        (cd "$APP" && mvn -q dependency:build-classpath -Dmdep.outputFile="$WORK/classpath" >/dev/null 2>&1)
    fi
    [ -s "$WORK/demo.json" ] || node "$REPO/demo-data/generate-demo-chapter.mjs" "$WORK/demo.json" >/dev/null
}

stop_port() {
    local pid_file="$WORK/$1.pid"
    [ -f "$pid_file" ] || return 0
    local pid; pid="$(cat "$pid_file")"
    if kill "$pid" 2>/dev/null; then for _ in $(seq 40); do kill -0 "$pid" 2>/dev/null || break; sleep .1; done; fi
    rm -f "$pid_file"
}

launch() { # port, "keep" to reuse the data already there
    local port="$1" store="$WORK/$1/store.json"
    stop_port "$port"; mkdir -p "$WORK/$port"
    if [ "${2:-}" != keep ] || [ ! -f "$store" ]; then
        rm -f "$store".*.secret # Keys that the last run saved beside its data.
        node -e '
            const fs = require("fs"), data = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
            Object.assign(data.settings, { appearanceMode: "system", cloudBackupEnabled: false, autoSendEnabled: false });
            fs.writeFileSync(process.argv[2], JSON.stringify(data));' "$WORK/demo.json" "$store"
    fi
    # Texts, advisor questions and phone access can only reach stand-in servers on this computer (the e2e specs run them), never the real ones.
    (cd "$APP" && SMS_SIMULATION_MODE=true TEXTBELT_BASE_URL="http://127.0.0.1:$((port + 1000))" AI_ADVISOR_PROXY_URL="http://127.0.0.1:$((port + 2000))/v1" MOBILE_SYNC_URL="${MOBILE_SYNC_URL:-http://127.0.0.1:$((port + 3000))}" exec "$JAVA_HOME/bin/java" -cp "target/classes:$(cat "$WORK/classpath")" com.fraternity.dues.App \
        "--server.port=$port" "--store.file.path=$store" --app.rate-limit.requests-per-minute=100000 --sms.credit-check.delay=86400000 >"$WORK/$port.log" 2>&1) &
    echo $! >"$WORK/$port.pid"
    for _ in $(seq 120); do curl -fs -o /dev/null "http://127.0.0.1:$port/health" && return 0; sleep .5; done
    echo "The app did not start on $port:" >&2; tail -20 "$WORK/$port.log" >&2; return 1
}

find_playwright() { # The project's own copy, else the machine's. Prints a folder to put on NODE_PATH.
    if [ -d "$APP/e2e/node_modules/@playwright/test" ]; then echo "$APP/e2e/node_modules"; return; fi
    local cli; cli="$(command -v playwright || true)"
    [ -n "$cli" ] || { echo "Playwright is missing. Run: cd DuesDesK-main/e2e && npm ci" >&2; return 1; }
    local package; package="$(dirname "$(readlink -f "$cli")")"
    mkdir -p "$WORK/modules/@playwright/test"
    echo "module.exports = require('$package/test');" >"$WORK/modules/@playwright/test/index.js"
    echo "$WORK/modules:$(dirname "$package")"
}

case "${1:-}" in
start)
    port=8790 keep=""
    for arg in "${@:2}"; do if [ "$arg" = --keep ]; then keep=keep; else port="$arg"; fi; done
    compile; launch "$port" "$keep"
    echo "http://127.0.0.1:$port  data: $WORK/$port/store.json  log: $WORK/$port.log" ;;
stop)
    if [ "${2:-8790}" = all ]; then for file in "$WORK"/*.pid; do [ -f "$file" ] && stop_port "$(basename "$file" .pid)"; done
    else stop_port "${2:-8790}"; fi ;;
unit)
    cd "$APP"
    if mvn -q test ${2:+"-Dtest=$2" -Dsurefire.failIfNoSpecifiedTests=false} >"$WORK/unit.log" 2>&1; then
        echo "Unit tests passed."
    else
        grep -E '^\[ERROR\]' "$WORK/unit.log" | head -40; echo "Full log: $WORK/unit.log"; exit 1
    fi ;;
e2e)
    shift; compile
    NODE_PATH="$(find_playwright)"; export NODE_PATH
    playwright="$(command -v playwright || echo "$APP/e2e/node_modules/.bin/playwright")"
    [ $# -gt 0 ] || set -- $(cd "$APP/e2e/tests" && ls ./*.spec.js | sed 's|^\./||; s|\.spec\.js$||')
    cat >"$WORK/playwright.config.js" <<CONFIG
module.exports = { testDir: '$APP/e2e/tests', timeout: 90000, expect: { timeout: 10000 }, workers: 1, reporter: [['line']],
    outputDir: '$WORK/results-' + process.env.E2E_PORT,
    use: { baseURL: 'http://127.0.0.1:' + process.env.E2E_PORT, acceptDownloads: true, viewport: { width: 1440, height: 960 } },
    projects: ['light', 'dark'].map(name => ({ name, use: { browserName: 'chromium', colorScheme: name } })) };
CONFIG
    run_one() { # name, spec, theme, port
        local ok=0
        if launch "$4"; then E2E_PORT="$4" "$playwright" test -c "$WORK/playwright.config.js" "$2" --project "$3" --trace off >"$WORK/e2e-$1.log" 2>&1 || ok=1
        else ok=1; fi
        stop_port "$4"
        echo "== $2 ($3): $(grep -E '^ +[0-9]+ (passed|failed|skipped|flaky)' "$WORK/e2e-$1.log" 2>/dev/null | tr -s ' \n' ' ')"
        if [ $ok -ne 0 ]; then grep -vE '^\s*$|^\[[0-9]+/' "$WORK/e2e-$1.log" | head -45 | cut -c1-220; touch "$WORK/e2e-failed"; fi
    }
    rm -f "$WORK/e2e-failed"
    # Each run is an app and a browser. Half the processors, at least two, keeps timing-sensitive checks honest.
    cores="$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)"; slots="${E2E_SLOTS:-$(( cores > 5 ? cores / 2 : 2 ))}"; port=8800
    for spec in "$@"; do for theme in light dark; do
        while [ "$(jobs -rp | wc -l)" -ge "$slots" ]; do sleep .3; done
        run_one "$spec-$theme" "$spec" "$theme" "$port" & port=$((port + 1))
    done; done
    wait
    [ ! -f "$WORK/e2e-failed" ] ;;
shot)
    NODE_PATH="$(find_playwright)" node -e '
        const { chromium } = require("@playwright/test"), [path, out, theme = "light", size = "1440x960", look] = process.argv.slice(1);
        const [width, height] = size.split("x").map(Number);
        (async () => {
            const browser = await chromium.launch();
            const page = await browser.newPage({ viewport: { width, height }, colorScheme: theme,
                ...(look === "desktop" ? { userAgent: "Mozilla/5.0 AppleWebKit/620.1 (KHTML, like Gecko) JavaFX/25 Safari/620.1" } : {}) });
            page.on("pageerror", error => console.log("PAGE ERROR", error.message));
            await page.goto("http://127.0.0.1:8790" + path); await page.waitForTimeout(700);
            await page.screenshot({ path: out }); await browser.close();
        })();' "${@:2}" ;;
*) sed -n '2,8p' "$0"; exit 2 ;;
esac
