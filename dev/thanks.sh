#!/usr/bin/env bash
# thanks.sh - terminal outro animation 🌺
# Usage: chmod +x thanks.sh && ./thanks.sh      (Ctrl+C to skip)

# ---------- edit your messages here ----------
MSG1="Thanks for watching"
MSG2="Thank you for your time and attention"
BOX_COLOR=213   # border color (256-color code): 213 pink, 51 cyan, 220 gold, 82 green, 255 white
# ---------------------------------------------

cols=$(tput cols)
rows=$(tput lines)
palette=(213 207 201 165 129 93 99 105 111 117)   # pink -> violet -> soft blue gradient
FLOWERS=("🌺" "🌸" "🌼" "🌷" "🍃" "🌻" "🏵️" "🌹")

cleanup() { tput cnorm; tput sgr0; tput cup $((rows - 1)) 0; echo; }
trap cleanup EXIT
trap 'exit 130' INT TERM

put() { tput cup "$1" "$2"; printf '%b' "$3"; }
color() { printf '\e[1;38;5;%sm' "${palette[$1 % ${#palette[@]}]}"; }

# 1) Rain of flowers
rain() {
  local n=$((cols / 4)) frames=$((rows * 2)) i f
  local -a x y k
  for ((i = 0; i < n; i++)); do
    x[i]=$(((RANDOM % ((cols - 2) / 2)) * 2))
    y[i]=$((-(RANDOM % rows)))
    k[i]=$((RANDOM % ${#FLOWERS[@]}))
  done
  for ((f = 0; f < frames; f++)); do
    for ((i = 0; i < n; i++)); do
      ((y[i] >= 0 && y[i] < rows - 1)) && put "${y[i]}" "${x[i]}" "  "
      ((y[i]++))
      ((y[i] >= 0 && y[i] < rows - 1)) && put "${y[i]}" "${x[i]}" "${FLOWERS[${k[i]}]}"
    done
    sleep 0.04
  done
}

# 2) Wipe the screen row by row
wipe() {
  local r
  for ((r = 0; r < rows; r++)); do
    tput cup "$r" 0; tput el
    sleep 0.015
  done
}

# 3) Rainbow box that draws itself
draw_box() {
  local w=$1 top=$2 left=$3 h=7 i
  local bc; bc=$(printf '\e[1;38;5;%sm' "$BOX_COLOR")
  put "$top" "$left" "${bc}╔"
  for ((i = 0; i < w - 2; i++)); do printf '═'; sleep 0.008; done
  printf '╗'
  for ((i = 1; i < h - 1; i++)); do
    put $((top + i)) "$left" "${bc}║"
    put $((top + i)) $((left + w - 1)) "${bc}║"
    sleep 0.04
  done
  put $((top + h - 1)) "$left" "${bc}╚"
  for ((i = 0; i < w - 2; i++)); do printf '═'; sleep 0.008; done
  printf '╝'
}

# 4) Typewriter with rainbow letters, centered
type_at() {
  local row=$1 text=$2 delay=$3 i
  local col=$(((cols - ${#text}) / 2))
  tput cup "$row" "$col"
  for ((i = 0; i < ${#text}; i++)); do
    color $((i * ${#palette[@]} / ${#text})); printf '%s' "${text:i:1}"
    sleep "$delay"
  done
}

# 5) Flower grows
grow() {
  local row=$1 col=$((cols / 2 - 1)) s
  for s in "🥀" "🌷" "🌺"; do
    put "$row" "$col" "$s"
    sleep 0.7
  done
}

# 6) Sparkles
sparkle() {
  local t=$1 i x y
  for ((i = 0; i < t; i++)); do
    x=$(((RANDOM % ((cols - 2) / 2)) * 2)); y=$((RANDOM % (rows - 1)))
    if ((y >= top - 1 && y <= top + 10 && x >= left - 2 && x <= left + w + 2)); then continue; fi
    put "$y" "$x" "✨"
    sleep 0.05
    put "$y" "$x" "  "
  done
}

tput civis
clear
rain
wipe

w=$((${#MSG2} + 8))
top=$((rows / 2 - 5))
left=$(((cols - w) / 2))
((top < 0)) && top=0
((left < 0)) && left=0

draw_box "$w" "$top" "$left"
type_at $((top + 2)) "$MSG1" 0.07
type_at $((top + 4)) "$MSG2" 0.04
grow $((top + 8))
sparkle 60
sleep 1.5
