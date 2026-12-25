// Package bridge 提供应用内用户态 Tailscale 节点（tsnet）与本地回环转发。
//
// 设计说明：易控自身作为一个 Tailscale 节点入网，只有易控的流量进入隧道，
// 不占用系统 VPN 槽位。Java 侧连接本地回环端口，本包将连接经隧道转发到
// 被控端私网地址的 ADB 端口；音视频流再经 ADB 端口转发中转，无需逐个
// 改造 Socket 创建点。
package bridge

import (
	"context"
	"fmt"
	"io"
	"net"
	"regexp"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"

	// Android 适配：应用 UID 无 NETLINK_ROUTE 权限，net.Interfaces()
	// 报 route ip+net: netlinkrib: permission denied，节点无法启动。
	// androidbin 注册接口列表回退（UDP 路由探测）、Android DNS 与
	// 系统 CA 证书，是官方为 Android 环境提供的适配包，必须引入。
	_ "tailscale.com/feature/androidbin"
)

// EventCallback 供 Java 侧接收节点状态变化与交互登录链接。
// gomobile 绑定支持接口回调，Java 侧实现本接口即可。
type EventCallback interface {
	// OnAuthURL 在需要交互登录时回调，参数为登录链接。
	OnAuthURL(url string)
	// OnState 在节点状态变化时回调，参数为状态文本。
	OnState(state string)
}

var (
	mu       sync.Mutex
	server   *tsnet.Server
	callback EventCallback
	state    = "stopped"
	authURL  string
	forwards = map[int]net.Listener{}
)

// SetCallback 注册事件回调，Start 之前调用。
func SetCallback(cb EventCallback) {
	mu.Lock()
	defer mu.Unlock()
	callback = cb
}

func setState(s string) {
	mu.Lock()
	state = s
	cb := callback
	mu.Unlock()
	if cb != nil {
		cb.OnState(s)
	}
}

var authURLPattern = regexp.MustCompile(`https://login\.tailscale\.com/\S+`)

// reportAuthURL 记录登录链接并回调 Java 侧（去重）。
func reportAuthURL(url string) {
	url = strings.TrimRight(url, ".,)")
	mu.Lock()
	changed := authURL != url
	authURL = url
	cb := callback
	mu.Unlock()
	if changed {
		setState("waiting-login")
		if cb != nil {
			cb.OnAuthURL(url)
		}
	}
}

// captureLog 捕获 tsnet 内部日志：交互登录链接经 UserLogf 输出，
// 在此解析并回调；其余日志经状态通道回传便于 ADB 日志排查。
func captureLog(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	if url := authURLPattern.FindString(msg); url != "" {
		reportAuthURL(url)
	}
}

// Start 启动内嵌节点。stateDir 为节点状态目录（应用私有目录），
// hostname 为节点名，authKey 为空时走交互登录（链接经 OnAuthURL 回调）。
// 本函数阻塞至节点入网或超时，Java 侧应在后台线程调用。
func Start(stateDir, hostname, authKey string) error {
	mu.Lock()
	if server != nil {
		mu.Unlock()
		return fmt.Errorf("节点已启动")
	}
	s := &tsnet.Server{
		Dir:      stateDir,
		Hostname: hostname,
		AuthKey:  authKey,
		UserLogf: captureLog,
		Logf:     captureLog,
	}
	server = s
	mu.Unlock()

	setState("starting")
	ctx, cancel := context.WithTimeout(context.Background(), 180*time.Second)
	defer cancel()
	// 交互登录时轮询状态获取登录链接，回调 Java 侧打开浏览器。
	go pollAuthURL(ctx, s)
	if _, err := s.Up(ctx); err != nil {
		setState("error: " + err.Error())
		return err
	}
	setState("running")
	return nil
}

func pollAuthURL(ctx context.Context, s *tsnet.Server) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-time.After(1 * time.Second):
		}
		lc, err := s.LocalClient()
		if err != nil {
			continue
		}
		st, err := lc.Status(ctx)
		if err != nil {
			continue
		}
		if st.AuthURL != "" {
			reportAuthURL(st.AuthURL)
		}
	}
}

// Stop 停止内嵌节点并关闭全部本地转发。
func Stop() error {
	mu.Lock()
	s := server
	server = nil
	for port, ln := range forwards {
		ln.Close()
		delete(forwards, port)
	}
	mu.Unlock()
	setState("stopped")
	if s == nil {
		return nil
	}
	return s.Close()
}

// Status 返回节点状态文本：stopped / starting / running / error: ...。
func Status() string {
	mu.Lock()
	defer mu.Unlock()
	return state
}

// AuthURL 返回最近一次交互登录链接，无则为空串。
func AuthURL() string {
	mu.Lock()
	defer mu.Unlock()
	return authURL
}

// Forward 在 127.0.0.1 随机端口监听，将连接经隧道转发到 target
// （形如 "100.x.x.x:5555"）。返回本地监听端口，Java 侧连接该端口即
// 等价于连接被控端私网地址。重复对同一 target 调用会新建监听，
// 调用方应在断开时调用 CloseForward 释放。
func Forward(target string) (int, error) {
	mu.Lock()
	s := server
	mu.Unlock()
	if s == nil {
		return 0, fmt.Errorf("节点未启动")
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	mu.Lock()
	forwards[port] = ln
	mu.Unlock()
	go func() {
		for {
			client, err := ln.Accept()
			if err != nil {
				return
			}
			go proxyConn(s, client, target)
		}
	}()
	return port, nil
}

// CloseForward 关闭指定本地转发端口。
func CloseForward(port int) {
	mu.Lock()
	ln, ok := forwards[port]
	if ok {
		delete(forwards, port)
	}
	mu.Unlock()
	if ok {
		ln.Close()
	}
}

func proxyConn(s *tsnet.Server, client net.Conn, target string) {
	defer client.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	remote, err := s.Dial(ctx, "tcp", target)
	cancel()
	if err != nil {
		return
	}
	defer remote.Close()
	done := make(chan struct{}, 2)
	go func() {
		io.Copy(remote, client)
		done <- struct{}{}
	}()
	go func() {
		io.Copy(client, remote)
		done <- struct{}{}
	}()
	<-done
}
