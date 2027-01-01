#!/data/data/com.termux/files/usr/bin/bash
# ============================================================
# PigPress 真机基准矩阵 — Termux 版 v2（2026-10-02 参数位修复）
# 用法: bash ~/bench_matrix.sh
# 产出: ~/bench_result.csv —— 内容整个发回会话
# 注意: PAQ 系吃内存，别开大 App
# ============================================================
OUT="$HOME/bench_result.csv"
echo "algo,level,file,size_in,size_out,seconds,MBps" > "$OUT"

B="${BENCH_TOOLS:-$HOME/bench_tools}"

# ---------- 样本生成（在固定目录，防 mktemp 混乱） ----------
W="$HOME/bench_work"
mkdir -p "$W"; cd "$W" || exit 1
rm -f text.txt log.txt bin.so rand.bin

find /data/data/com.termux/files/usr/share -name "*.md" -size +5k 2>/dev/null | head -20 | xargs cat > text.txt
[ "$(stat -c%s text.txt 2>/dev/null || echo 0)" -lt 100000 ] && \
  yes "PigPress benchmark line for compression testing. " | head -c 500000 >> text.txt

seq 1 100000 | awk '{print $1, rand(), $1*7%1000, "log line padding padding"}' | head -c 2000000 > log.txt

[ -f "$B/libpigpress_xz.so" ] && cp "$B/libpigpress_xz.so" bin.so
head -c 1048576 /dev/urandom > rand.bin

echo "--- 样本: $(ls -la text.txt log.txt bin.so rand.bin 2>/dev/null | awk '{print $9, $5}' | tr '\n' ' ')"

# ---------- 执行器: algo level file 后面全是工具参数（参数位已修复） ----------
run() { # <algo> <level> <file> <cmd...>
  local algo=$1 level=$2 f=$3; shift 3
  local exe; exe="$B/libpigpress_${algo}.so"
  if [ ! -x "$exe" ]; then echo "SKIP $algo ($exe)" >&2; return; fi
  local s_in rc t0 t1 s_out sec mbps
  s_in=$(stat -c%s "$f")
  t0=$(date +%s.%N)
  "$exe" "$@" > out.bin 2>/dev/null
  rc=$?
  t1=$(date +%s.%N)
  if [ $rc -ne 0 ] || [ ! -s out.bin ]; then
    echo "$algo,$level,$(basename $f),$s_in,FAIL($rc),0,0" >> "$OUT"; return
  fi
  s_out=$(stat -c%s out.bin)
  sec=$(awk "BEGIN{print $t1-$t0}")
  mbps=$(awk "BEGIN{printf \"%.2f\", $s_in/1048576/$sec}")
  echo "$algo,$level,$(basename $f),$s_in,$s_out,$sec,$mbps" >> "$OUT"
}

# ---------- 传统流式 ----------
for F in text.txt log.txt; do
  run xz       6  "$F" -T0 -6 -c "$F"
  run libdeflate 12 "$F" -12 -c "$F"
  run brotli   9  "$F" -q 9 -c "$F"
  run lzip     6  "$F" -6 -c "$F"
  run lzop     9  "$F" -9 -c "$F"
done

# ---------- 多态后缀（参数特殊） ----------
run bzip3  5  text.txt -c text.txt
run zopfli 15 text.txt --i15 -c text.txt
run lpaq1  5  text.txt 5 text.txt out2.bin
run pcompress 7 text.txt -c lzmaMt -l 7 text.txt -

# ---------- 二进制 + 随机 ----------
for F in bin.so rand.bin; do
  run xz     6 "$F" -T0 -6 -c "$F"
  run libdeflate 12 "$F" -12 -c "$F"
  run brotli 5 "$F" -q 5 -c "$F"
done

echo "=== 完成。结果: $OUT ==="
echo "=== 把 bench_result.csv 内容整个发回会话 ==="
