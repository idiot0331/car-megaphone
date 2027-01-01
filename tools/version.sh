#!/usr/bin/env bash
# 这一次该发哪个版本号。源码和 CHANGELOG.md 里只写三个数（1.9.0），pre 号不用写，这里看标签自己加：
#   这个版本号还没发布过      发它自己：1.9.0
#   发布过了，软件又改过      接着上一次加一：1.9.0.1、1.9.0.2……给人看的写成「1.9.0 pre1」
#   发布过了，软件没动        不发。只改了说明、测试、流程的都算没动
# 用法：
#   tools/version.sh                        打印四行：name= code= last=（这个版本号上一次发的是哪一个） publish=yes|no
#   tools/version.sh stamp 1.9.0.1 10901    把版本号写进手上这份源码，打包前用，不要提交
#   tools/version.sh notes 1.9.0.1 1.9.0    这一版的说明，会显示在软件的更新弹窗里。后一个是上面的 last，没有就不写
#   tools/version.sh codes                  发布过的每一版和它的代号，一行一个
# 要看得到全部标签和历史，浅克隆下来的不行
set -euo pipefail
cd "${ROOT:-$(dirname "$0")/..}"
# 会进安装包的，和决定怎么打包的。电台的单子不算：车机自己会来取新的，不用为它发一版
APP=(car/AndroidManifest.xml car/src car/res car/assets phone/AndroidManifest.xml phone/src phone/res phone/assets shared/src shared/tell.txt LICENSE LICENSE-MIT tools/build-car.sh tools/build-phone.sh tools/pack.py ':(exclude)car/assets/radio.json')
show() { sed -E 's/^([0-9]+\.[0-9]+\.[0-9]+)\.([0-9]+)$/\1 pre\2/' <<< "$1"; }

# 代号给系统比大小，每发布一次都要变大。后两段不超过 9 时照着版本号写：1.9.0 是 10900，1.9.0.1 是 10901。
# 装着 1.8.0 pre1 的要从它倒推版本号。超过 9 了，就比上一个大 1：1.10.9 是 11090，1.10.10 是 11091。
# 标准输入是按先后排好的版本号，每个后面添上代号
codes() { awk -F. '{c = $1 * 10000 + $2 * 100 + $3 * 10 + $4; n = $3 > 9 || $4 > 9 || c <= n ? n + 1 : c; print $0, n}'; }
# 发布过的，按先后排好
tags() { git tag -l 'v*' | sed 's/^v//' | grep -E '^[0-9]+(\.[0-9]+){2,3}$' | sort -V || true; }

# CHANGELOG.md 里某一版那一节，不要空行
section() { tr -d '\r' | awk -v t="## $1" '/^## / {on = $0 == t; next} on && NF'; }

case ${1:-} in
  '')
    V=$(grep -oE 'versionName="[^"]+' car/AndroidManifest.xml | cut -d'"' -f2)
    [[ $V =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "::error::版本号只写三个数，pre 号会自己加：$V" >&2; exit 1; }
    all=$(tags)
    last=$(grep -E "^${V//./\\.}(\.[0-9]+)?$" <<< "$all" | tail -1 || true)
    name=$V publish=yes
    if [ -n "$last" ]; then
      if git diff --quiet "v$last" HEAD -- "${APP[@]}"; then name=$last publish=no
      else n=${last#"$V"}; n=${n#.}; name=$V.$((${n:-0} + 1)); fi
    fi
    printf 'name=%s\ncode=%s\nlast=%s\npublish=%s\n' "$name" "$(printf '%s\n%s\n' "$all" "$name" | grep . | sort -Vu | sed "/^${name//./\\.}\$/q" | codes | tail -1 | cut -d' ' -f2)" "$last" $publish
    ;;
  stamp)
    sed -i -E "s/versionCode=\"[0-9]+\"/versionCode=\"$3\"/; s/versionName=\"[^\"]+\"/versionName=\"$2\"/" car/AndroidManifest.xml phone/AndroidManifest.xml
    sed -i -E "s/NAME = \"[^\"]+\";/NAME = \"$2\";/; s/CODE = [0-9]+;/CODE = $3;/" shared/src/com/car/talk/link/AppVersion.java
    ;;
  notes)
    # pre 版写的是比上一次多了什么：这一节里新添的几条；一条没添，就用提交的标题。后面接着列出前几次的，免得隔了几版才更新的人漏看
    base=$(cut -d. -f1-3 <<< "$2") to=HEAD head=''
    [ -n "$(section "$base" < CHANGELOG.md)" ] || { echo "::error::CHANGELOG.md 里没写 $base" >&2; exit 1; }
    for from in $([ -z "${3:-}" ] || git tag -l "v$base" "v$base.*" | sort -rV); do
      new=$(git show "$to:CHANGELOG.md" | section "$base" | grep -vxFf <(git show "$from:CHANGELOG.md" | section "$base"; echo -) || true)
      [ -n "$new" ] || new=$(git log --reverse --no-merges --format='- %s' "$from..$to" -- "${APP[@]}")
      printf '%s%s\n' "$head" "${new:-- 小修小补}"
      to=$from head=$(printf '\n%s 的改动：\n.' "$(show "${from#v}")"); head=${head%.}
    done
    printf '%s%s\n' "$head" "$(git show "$to:CHANGELOG.md" | section "$base")"
    ;;
  codes) tags | codes;;
  show) show "$2";;
  *) echo "不认识 $1" >&2; exit 2;;
esac
