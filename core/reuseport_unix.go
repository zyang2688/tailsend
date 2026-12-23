//go:build darwin || linux || android

package core

import "golang.org/x/sys/unix"

// SO_REUSEPORT：电脑上和官方 LocalSend 同时开着测试时也能绑上组播端口。
// 用 x/sys 的常量：标准库 syscall 在 linux/amd64 上没有这个。
func setReusePort(fd int) { unix.SetsockoptInt(fd, unix.SOL_SOCKET, unix.SO_REUSEPORT, 1) }
