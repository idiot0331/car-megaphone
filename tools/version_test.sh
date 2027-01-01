#!/usr/bin/env bash
# version.sh 的自检：临时建一个小仓库，照着平时发版的顺序走一遍。用法: bash tools/version_test.sh
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT; bad=0
export ROOT="$T" GIT_CONFIG_GLOBAL=/dev/null GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@t GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@t
check() { if [ "$1" = "$2" ]; then echo "  通过  $3"; else echo "  失败  $3：是「$1」，该是「$2」"; bad=1; fi; }
v() { bash "$HERE/version.sh" "$@" 2>&1; }
now() { v | cut -d= -f2 | xargs; }          # 版本号 代号 上一次 发不发（没有上一次就少一项）
put() { git add -A && git commit -qm "$1"; }
base() { sed -i -E "s/versionName=\"[^\"]+\"/versionName=\"$1\"/" car/AndroidManifest.xml phone/AndroidManifest.xml; }

echo "== 版本号"
cd "$T" && git init -q . && git config core.autocrlf false
mkdir -p {car,phone}/{src,res,assets} shared/src/com/car/talk/link tools docs
for w in car phone; do printf '<manifest package="x"\n    android:versionCode="10900"\n    android:versionName="1.9.0">\n' > $w/AndroidManifest.xml; echo a > $w/src/A.java; done
printf '    public static final String NAME = "1.9.0";\n    public static final int CODE = 10900;\n' > shared/src/com/car/talk/link/AppVersion.java
printf '# 更新记录\n\n## 1.9.0\n\n- 甲\n- 乙\n\n## 1.8.1\n\n- 旧的\n' > CHANGELOG.md
put 头一次; for t in 1.8.0 1.8.0.1 1.8.1; do git tag v$t; done
check "$(now)" "1.9.0 10900 yes" "没发布过的：就发它"
check "$(v notes 1.9.0)" "$(printf -- '- 甲\n- 乙')" "说明就是 CHANGELOG 里那一节"
git tag v1.9.0
check "$(now)" "1.9.0 10900 1.9.0 no" "刚发布完：不再发"
echo x > README.md; echo x > docs/a.md; mkdir -p car/test; echo x > car/test/T.java; put 只改说明和测试
check "$(now)" "1.9.0 10900 1.9.0 no" "只改了说明和测试：不发"
mkdir -p car/assets; echo x > car/assets/radio.json; put 换了电台地址
check "$(now)" "1.9.0 10900 1.9.0 no" "只改了电台的单子：不发，车机自己会来取"
echo b > car/src/A.java; put 修好了锁车不响
check "$(now)" "1.9.0.1 10901 1.9.0 yes" "软件改过了：pre 号自己加一"
check "$(v notes 1.9.0.1 1.9.0)" "$(printf -- '- 修好了锁车不响\n\n1.9.0 的改动：\n- 甲\n- 乙')" "CHANGELOG 没添新的：用提交的标题"
sed -i 's/^- 乙$/- 乙\n- 丙/' CHANGELOG.md; put 补一条说明
check "$(v notes 1.9.0.1 1.9.0)" "$(printf -- '- 丙\n\n1.9.0 的改动：\n- 甲\n- 乙')" "CHANGELOG 添了新的：新的放前面"
check "$(v show 1.9.0.1) / $(v show 1.9.0)" "1.9.0 pre1 / 1.9.0" "给人看的写法"
git tag v1.9.0.1; echo c > shared/src/B.java; put 再改
check "$(now)" "1.9.0.2 10902 1.9.0.1 yes" "接着上一次加"
check "$(v notes 1.9.0.2 1.9.0.1)" "$(printf -- '- 再改\n\n1.9.0 pre1 的改动：\n- 丙\n\n1.9.0 的改动：\n- 甲\n- 乙')" "隔了几版才更新的，前几次改了什么也看得到"
git rm -q shared/src/B.java; put 改回去
check "$(now)" "1.9.0.1 10901 1.9.0.1 no" "改了又改回去，和发布的一样：不发"
for i in 2 3 4 5 6 7 8 9; do git tag v1.9.0.$i; done; echo d > phone/src/A.java; put 又改
check "$(now)" "1.9.0.10 10910 1.9.0.9 yes" "pre 号没有上限，1.9.0.10 排在 1.9.0.9 后面"
git tag v1.9.0.10; base 1.9.1; put 新版本
check "$(now)" "1.9.1 10911 yes" "代号被前面占了：比上一个大 1"
git tag v1.9.1; base 1.10.0; put 又一版
check "$(now)" "1.10.0 11000 yes" "后面的回到照着版本号写"
base 1.9.12; put 修订号过了十
check "$(now | cut -d' ' -f1-2)" "1.9.12 10912" "修订号超过 9：比上一个大 1"
git tag v1.9.12; base 1.10.0; put 又一个小版本
check "$(now)" "1.10.0 11000 yes" "修订号过了十以后，下一个小版本还是照着版本号写"
check "$(v codes | tail -3 | xargs)" "1.9.0.10 10910 1.9.1 10911 1.9.12 10912" "能列出每一版的代号"
v stamp 1.10.0.3 11003
check "$(cat car/AndroidManifest.xml phone/AndroidManifest.xml shared/src/com/car/talk/link/AppVersion.java | grep -oE '1\.10\.0\.3|\b11003\b' | sort | uniq -c | xargs)" "3 1.10.0.3 3 11003" "打包前三个地方都写上"
base 1.10.0.3; put 写错了
case $(v) in *只写三个数*) check 1 1 "源码里写了 pre 号：拦下来";; *) check 0 1 "源码里写了 pre 号：拦下来";; esac

echo "== 这个仓库"
cd "$HERE/.."; unset ROOT
if [ -n "$(git tag -l v1.8.1)" ]; then
  for t in $(git tag -l 'v*'); do
    c=$(git show "$t:car/AndroidManifest.xml" | grep -oE 'versionCode="[0-9]+' | cut -d'"' -f2) n=$(git show "$t:car/AndroidManifest.xml" | grep -oE 'versionName="[^"]+' | cut -d'"' -f2)
    [ "v$n" != "$t" ] || echo "$n $c"          # pre 号是打包时才写上的，那些标签里看不出来
  done | sort -V > "$T/was"
  check "$(grep -Fxf "$T/was" <(v codes))" "$(cat "$T/was")" "发布过的代号都对得上"
fi
out=$(v); echo "$out" | sed 's/^/    /'
check "$(grep -cE '^(name=[0-9.]+|code=[0-9]+|last=[0-9.]*|publish=(yes|no))$' <<< "$out")" 4 "算得出来"
[ $bad = 0 ] && echo 全部通过 || echo 有没过的
exit $bad
