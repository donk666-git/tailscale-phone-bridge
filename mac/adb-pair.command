#!/bin/zsh
export PATH="/opt/homebrew/bin:$PATH"
set -u

function stop_pairing {
  print -r -- "$1"
  exit 1
}

function read_port {
  local entry
  read -r "entry?$1" || exit 1
  [[ "$entry" == <1-65535> ]] || stop_pairing '请输入有效端口数字（1-65535）。'
  port="$entry"
}

print '请让手机和 Mac 连接同一 Wi-Fi。在手机「无线调试」页点「使用配对码配对设备」并保持弹窗打开。'
read -r 'phone?手机配对弹窗的局域网 IPv4 地址 > '
[[ "$phone" == <0-255>.<0-255>.<0-255>.<0-255> ]] || stop_pairing 'IPv4 地址格式错误。'
read_port '弹窗中的配对端口 > '

print '请在下方输入手机显示的 6 位配对码并回车（输入时隐藏）。'
read -rs 'paircode?配对码 > ' || exit 1
print
[[ "$paircode" == [0-9][0-9][0-9][0-9][0-9][0-9] ]] || stop_pairing '配对码应为 6 位数字。'

response=$(print -r -- "$paircode" | adb pair "$phone:$port" 2>&1)
unset paircode
[[ "$response" == *'Successfully paired'* ]] || stop_pairing '配对未成功，请核对端口和配对码重试。'

print '配对成功。请回到「无线调试」主页。'
read_port '主页「IP 地址和端口」中冒号后的连接端口 > '
read -r 'ts_ip?可选：输入手机 Tailscale IPv4 以优先通过 Tailscale 连接（直接回车跳过）> '

if [[ -n "$ts_ip" ]]; then
  target="$ts_ip:$port"
  if nc -z -G 4 "$ts_ip" "$port" 2>/dev/null; then
    adb connect "$target"
    if [[ "$(adb -s "$target" get-state 2>/dev/null)" == device ]]; then
      print 'Tailscale 调试连接成功。设备型号：'
      adb -s "$target" shell getprop ro.product.model
      exit 0
    fi
  fi
  print 'Tailscale 暂未连通，改用局域网地址连接。'
fi

target="$phone:$port"
adb connect "$target"
[[ "$(adb -s "$target" get-state 2>/dev/null)" == device ]] || stop_pairing '已配对但连接失败，请核对主页端口。'
print '局域网调试连接成功。设备型号：'
adb -s "$target" shell getprop ro.product.model
