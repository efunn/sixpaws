#!/bin/bash
# Build this folder on the phone and install it there.
#
#   ./phone.sh check     compile the Java on this laptop, no phone needed
#   ./phone.sh build     send the code to the phone and build it
#   ./phone.sh deploy    build, install and open the app (tap Install on the phone)
#   ./phone.sh status    connection, and whether the phone has newer code
#   ./phone.sh logs      follow the app's logs (needs a USB cable)
#
# deploy stops if the phone's own project has changes this folder lacks.
# Use "deploy --force" to install anyway. Neither ever edits that project.
set -euo pipefail
cd "$(dirname "$0")"

[ -f .phone.env ] || {
    echo "Create .phone.env with PHONE_HOST=user@address and PHONE_PORT=port" >&2
    exit 1
}
. ./.phone.env

PACKAGE=$(sed -n 's/^package=//p' blackwall-app.properties)
REMOTE='projects/sixpaws-laptop' # where laptop builds go, under the phone's home folder
PHONE_PROJECT='projects/sixpaws' # the phone's own copy, only ever read

# For when a command on the phone failed. ssh itself fails with 255.
phone_failed() {
    if [ "$1" = 255 ]; then
        echo "Couldn't connect to the phone. Is Wishware open on it?" >&2
    else
        echo "Connected, but couldn't read $PHONE_PROJECT on the phone." >&2
    fi
    exit 1
}

on_phone() { ssh -p "$PHONE_PORT" -o ConnectTimeout=10 "$PHONE_HOST" "$@"; }

check() {
    local java_home=${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}
    local sdk=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
    local jar res out
    jar=$(ls "$sdk"/platforms/*/android.jar | sort -V | tail -1)
    out=$(mktemp -d)
    trap 'rm -rf "$out"' RETURN
    # Generates R.java, which the code uses to refer to things in res/.
    local aapt2
    aapt2=$(ls "$sdk"/build-tools/*/aapt2 | sort -V | tail -1)
    "$aapt2" compile --dir res -o "$out/res.zip"
    "$aapt2" link -I "$jar" --manifest AndroidManifest.xml --java "$out/gen" -o "$out/unused.apk" "$out/res.zip"
    mkdir "$out/classes"
    find src "$out/gen" -name '*.java' -print0 |
        xargs -0 "$java_home/bin/javac" -nowarn -Xlint:-options -source 17 -target 17 -cp "$jar" -d "$out/classes"
    echo "Compiles."
}

# Prints what the phone's own project has that this folder doesn't. Fails if anything.
phone_is_ahead() {
    local head dirty
    head=$(on_phone "git -C $PHONE_PROJECT rev-parse HEAD") || phone_failed $?
    dirty=$(on_phone "git -C $PHONE_PROJECT status --porcelain") || phone_failed $?
    if ! git merge-base --is-ancestor "$head" HEAD 2>/dev/null; then
        echo "The phone's project has commits this folder doesn't (${head:0:7}). Push them from the phone, then git pull here."
        return 0
    fi
    if [ -n "$dirty" ]; then
        echo "The phone's project has uncommitted changes:"
        echo "$dirty"
        return 0
    fi
    return 1
}

send() {
    local items=(AndroidManifest.xml blackwall-app.properties res src)
    [ -d assets ] && items+=(assets)
    COPYFILE_DISABLE=1 tar --no-xattrs --exclude .DS_Store -czf - "${items[@]}" |
        on_phone "set -e
            mkdir -p $REMOTE; cd $REMOTE
            rm -rf res src assets
            tar -xzf -"
    echo "Sent to the phone."
}

build() {
    send
    # The label has to be right while building. Changing it afterward keeps the
    # phone's own builder from finding two projects called SixPaws.
    on_phone "result=0
        blackwall-app build \$HOME/$REMOTE || result=\$?
        sed -i 's/^label=.*/&-laptop/' $REMOTE/blackwall-app.properties
        exit \$result"
}

case "${1:-}" in
    check) check ;;
    build) build ;;
    deploy)
        if [ "${2:-}" != --force ] && phone_is_ahead; then
            echo "Stopped. To install this folder's version anyway: ./phone.sh deploy --force"
            exit 1
        fi
        build
        echo "Look at the phone: tap Install or Update if it asks."
        on_phone "blackwall-app install --launch \$HOME/$REMOTE/build/blackwall/app-debug.apk"
        ;;
    status)
        on_phone 'echo "Connected to $(getprop ro.product.model), Android $(getprop ro.build.version.release)"' || phone_failed $?
        phone_is_ahead || echo "The phone's project has nothing new."
        ;;
    logs)
        pid=$(adb shell pidof "$PACKAGE" | tr -d '\r') || true
        [ -n "$pid" ] || { echo "Plug in the phone with USB debugging on, and open the app first." >&2; exit 1; }
        adb logcat --pid="$pid"
        ;;
    *) sed -n '2,12s/^# \{0,1\}//p' "$0"; exit 1 ;;
esac
