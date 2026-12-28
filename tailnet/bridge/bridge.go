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
	"net/netip"
	"os"
	"regexp"
	"runtime"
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
	// OnLog 在节点启动各阶段回调阶段日志（已脱敏，不含登录链接原文），
	// 供 Java 侧写入日志文件定位启动挂起位置。
	OnLog(msg string)
}

func init() {
	// DNS 解析走 cgo/bionic：gomobile 为 android+cgo 构建，Go 在
	// Android 上强制 cgo 解析器，经 bionic getaddrinfo 访问系统
	// dnsproxyd，获得系统每网络 DNS 配置（官方 Tailscale 应用同路）。
	// 切勿设置 GODEBUG=netdns=go：纯 Go 解析器在 Android 无
	// /etc/resolv.conf 可读，默认向 [::1]:53 查询被拒绝，节点停在
	// profile migrate 后无法进入登录流程（2026-12-28 SP300 实测）。
	// androiddns 的自动安装仅覆盖无 cgo 构建，此处不适用。
	_ = os.Unsetenv("GODEBUG")
}

var (
	mu        sync.Mutex
	startAt   time.Time
	server    *tsnet.Server
	callback  EventCallback
	state     = "stopped"
	authURL   string
	lastError string
	forwards  = map[int]net.Listener{}
	inbound   = map[int]net.Listener{}
	logQueue  = make(chan string, 256)

	// 阶段日志节流：相同行 60 秒内只回传一次（tsnet 登录提示约每
	// 5 秒重复输出，不节流会刷满日志并挤掉真正的阶段信息）。
	stageMu         sync.Mutex
	lastStageMsg    string
	lastStageAt     time.Time
	stageSuppressed int
)

func init() {
	// 阶段日志异步回传：tsnet 内部日志可能在持有 ipn 锁时输出，
	// 同步回调 Java 写文件存在死锁与阻塞后端的风险。
	go func() {
		for msg := range logQueue {
			mu.Lock()
			cb := callback
			mu.Unlock()
			if cb != nil {
				cb.OnLog(msg)
			}
		}
	}()
}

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

var authURLPattern = regexp.MustCompile(`https://login\.tailsc\S*`)
var authKeyPattern = regexp.MustCompile(`tskey-[A-Za-z0-9\-]+`)
var emailPattern = regexp.MustCompile(`[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}`)
var ipv4Pattern = regexp.MustCompile(`(?:[0-9]{1,3}\.){3}[0-9]{1,3}`)
var ipv6Pattern = regexp.MustCompile(`(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}`)

// sanitizeLog 脱敏：登录链接、auth key、账号邮箱与公网 IP 永不进入
// 日志；私网/回环/链路本地地址与 peer 短 ID 保留，保证诊断完整。
// Java 侧 AppLog 有同一规则，此处先行脱敏构成双重防护。
func sanitizeLog(msg string) string {
	msg = authURLPattern.ReplaceAllString(msg, "[登录链接已脱敏]")
	msg = authKeyPattern.ReplaceAllString(msg, "[auth key 已脱敏]")
	msg = emailPattern.ReplaceAllString(msg, "[邮箱已脱敏]")
	msg = ipv4Pattern.ReplaceAllStringFunc(msg, maskPublicIP)
	msg = ipv6Pattern.ReplaceAllStringFunc(msg, func(candidate string) string {
		if !strings.Contains(candidate, "::") {
			return candidate
		}
		return maskPublicIP(candidate)
	})
	return msg
}

// maskPublicIP 公网地址替换为脱敏标记，其余原样保留。
func maskPublicIP(candidate string) string {
	addr, err := netip.ParseAddr(candidate)
	if err != nil {
		return candidate
	}
	if addr.IsPrivate() || addr.IsLoopback() || addr.IsLinkLocalUnicast() ||
		addr.IsLinkLocalMulticast() || addr.IsMulticast() || addr.IsUnspecified() {
		return candidate
	}
	if addr.Is4() {
		b := addr.As4()
		// 100.64.0.0/10 运营商级 NAT 段为组网私网地址，保留
		if b[0] == 100 && b[1] >= 64 && b[1] <= 127 {
			return candidate
		}
		// 198.18.0.0/15 基准测试段（本地代理虚拟地址）保留
		if b[0] == 198 && (b[1] == 18 || b[1] == 19) {
			return candidate
		}
	}
	return "[公网IP已脱敏]"
}

func setLastError(err error) {
	mu.Lock()
	defer mu.Unlock()
	if err == nil {
		lastError = ""
	} else {
		lastError = sanitizeLog(err.Error())
	}
}

// reportAuthURL 记录登录链接并回调 Java 侧（去重）。
func reportAuthURL(url string) {
	url = strings.TrimRight(url, ".,)")
	mu.Lock()
	changed := authURL != url
	authURL = url
	cb := callback
	mu.Unlock()
	if changed {
		mu.Lock()
		elapsed := time.Since(startAt).Milliseconds()
		mu.Unlock()
		stageLog(fmt.Sprintf("阶段：已获取交互登录链接（启动后 %d 毫秒），等待用户在浏览器授权", elapsed))
		setState("waiting-login")
		if cb != nil {
			cb.OnAuthURL(url)
		}
	}
}

// stageLog 回传启动阶段日志到 Java 侧落盘。登录链接属于临时授权凭据，
// 一律脱敏后再回传，日志文件只保留阶段信息。
func stageLog(msg string) {
	msg = sanitizeLog(msg)
	if len(msg) > 500 {
		msg = msg[:500] + "...(truncated)"
	}
	// 相同行节流：60 秒内重复只计数，下一次放行时标注抑制条数
	stageMu.Lock()
	if msg == lastStageMsg && time.Since(lastStageAt) < 60*time.Second {
		stageSuppressed++
		stageMu.Unlock()
		return
	}
	lastStageMsg = msg
	lastStageAt = time.Now()
	if stageSuppressed > 0 {
		msg = fmt.Sprintf("%s（此前 60 秒内相同日志已抑制 %d 条）", msg, stageSuppressed)
		stageSuppressed = 0
	}
	stageMu.Unlock()
	select {
	case logQueue <- msg:
	default:
		// 队列满时丢弃阶段日志，不阻塞节点启动
	}
}

// captureLog 捕获 tsnet 内部日志：交互登录链接经 UserLogf 输出，
// 在此解析并回调；其余日志脱敏后回传为阶段日志，便于定位启动挂起
// （例如停在 profile migrate 之后未进入登录流程）。
func captureLog(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	if url := authURLPattern.FindString(msg); url != "" {
		reportAuthURL(url)
	}
	stageLog("tsnet: " + msg)
}

// Start 启动内嵌节点。stateDir 为节点状态目录（应用私有目录），
// hostname 为节点名，authKey 为空时走交互登录（链接经 OnAuthURL 回调），
// proxy 为本地代理地址（如 http://127.0.0.1:7890），为空时直连。
// 本函数阻塞至节点入网或超时，Java 侧应在后台线程调用。
func Start(stateDir, hostname, authKey, proxy string) error {
	mu.Lock()
	startAt = time.Now()
	mu.Unlock()
	// 代理：tsnet 控制面与 DERP 中继的 TCP 连接经 tshttpproxy 读取
	// HTTPS_PROXY/HTTP_PROXY 环境变量走 HTTP CONNECT 代理。移动网络
	// 直连 DERP 服务器 IP 常被拦截或超时（域名流量虽可被系统 VPN
	// 捕获，IP 直连与 IPv6 仍会失败），经本地代理（如 FlClash 混合
	// 端口）更稳定。注意环境变量可能被 tshttpproxy 缓存，运行中途
	// 更改代理设置可能需重启应用才完全生效。
	if proxy != "" {
		_ = os.Setenv("HTTPS_PROXY", proxy)
		_ = os.Setenv("HTTP_PROXY", proxy)
		_ = os.Setenv("NO_PROXY", "localhost,127.0.0.1")
		// CONNECT 代理以域名为目标，controlplane 等域名由代理端解析，
		// 绕开本地解析器在系统 VPN（TUN）环境下解析超时的问题
		// （K90 实测 TryLogin fetch control key 解析超时、bootstrap
		// 兜底又因 IPv6 无路由失败）。
		stageLog("阶段：节点经本地代理连接控制面与 DERP 中继，代理=" + proxy +
			"，域名由代理端解析")
	} else {
		_ = os.Unsetenv("HTTPS_PROXY")
		_ = os.Unsetenv("HTTP_PROXY")
		stageLog("阶段：节点直连控制面与 DERP 中继（未使用代理），域名由本地解析")
		// 直连时先做一次解析诊断并记录路径与结果，定位解析超时类故障
		go func() {
			lookupAt := time.Now()
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
			defer cancel()
			addrs, err := net.DefaultResolver.LookupHost(ctx, "controlplane.tailscale.com")
			if err != nil {
				stageLog(fmt.Sprintf("阶段：本地解析 controlplane.tailscale.com 失败（耗时 %d 毫秒）：%s",
					time.Since(lookupAt).Milliseconds(), err.Error()))
			} else {
				stageLog(fmt.Sprintf("阶段：本地解析 controlplane.tailscale.com 成功（耗时 %d 毫秒，结果 %s）",
					time.Since(lookupAt).Milliseconds(), strings.Join(addrs, ",")))
			}
		}()
	}
	// Android 应用进程无 HOME、缓存与临时目录环境，logpolicy 找不到
	// 日志状态存放位置会 panic（no safe place found to store log
	// state），进程在 profile migrate 后直接崩溃。启动前把日志、
	// HOME 与临时目录全部指向应用私有状态目录。
	_ = os.MkdirAll(stateDir, 0700)
	_ = os.Setenv("TS_LOGS_DIR", stateDir)
	_ = os.Setenv("HOME", stateDir)
	_ = os.Setenv("TMPDIR", stateDir)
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
	authURL = ""
	mu.Unlock()

	setState("starting")
	// 交互登录需要用户切换到浏览器完成授权，独立使用 10 分钟超时，
	// 不与后续连接超时共用计时；auth key 登录维持 180 秒。
	timeout := 180 * time.Second
	if authKey == "" {
		timeout = 600 * time.Second
	}
	stageLog(fmt.Sprintf("阶段：创建节点完成，开始入网（登录超时 %d 秒，交互登录=%v）",
		int(timeout.Seconds()), authKey == ""))
	// 启动看门狗：后端启动 20 秒未返回时把 goroutine 栈写入阶段日志，
	// 定位停在 profile migrate 之后的阻塞点（SP300 实测 s.Start 不返回）。
	startDone := make(chan struct{})
	go func() {
		select {
		case <-startDone:
		case <-time.After(20 * time.Second):
			buf := make([]byte, 64*1024)
			n := runtime.Stack(buf, true)
			stack := string(buf[:n])
			stageLog("阶段：后端启动超过 20 秒未返回，goroutine 栈如下")
			for len(stack) > 0 {
				chunk := stack
				if len(chunk) > 450 {
					chunk = stack[:450]
				}
				stageLog("栈：" + chunk)
				stack = stack[len(chunk):]
			}
		}
	}()
	// 先显式启动后端再轮询：轮询经 LocalClient 触发 Start 会与
	// Up 并发进入 doInit，Android 上曾表现为停在 profile migrate。
	startErr := s.Start()
	close(startDone)
	if err := startErr; err != nil {
		setLastError(err)
		stageLog("阶段：后端启动失败，开始清理：" + err.Error())
		cleanupAfterFailure(s)
		return err
	}
	stageLog(fmt.Sprintf("阶段：后端启动完成（耗时 %d 毫秒），等待入网或交互登录",
		time.Since(startAt).Milliseconds()))
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	// 交互登录时轮询状态获取登录链接，回调 Java 侧打开浏览器。
	go pollAuthURL(ctx, s)
	if _, err := s.Up(ctx); err != nil {
		setLastError(err)
		// 启动失败必须清理：关闭节点与全部转发、清空状态，
		// 否则下一次 Start 会误报「节点已启动」且无法重试。
		stageLog(fmt.Sprintf("阶段：入网失败（耗时 %d 毫秒），开始清理：%s",
			time.Since(startAt).Milliseconds(), err.Error()))
		cleanupAfterFailure(s)
		stageLog("阶段：清理完成，状态回 stopped，可重新启动")
		return err
	}
	mu.Lock()
	authURL = ""
	mu.Unlock()
	setLastError(nil)
	path := "直连"
	if proxy != "" {
		path = "经本地代理 " + proxy
	}
	stageLog(fmt.Sprintf("阶段：入网成功（总耗时 %d 毫秒，成功路径：%s）",
		time.Since(startAt).Milliseconds(), path))
	// 被控端入站转发：tsnet 节点本身不把入站连接转到本机端口，
	// 主控端拨本节点私网地址的 ADB/服务端口会被拒绝。在节点上
	// 监听 5555（ADB）与 25166（易控服务），转发到本机对应端口，
	// 主控端即可经隧道直连本机被控服务。
	startInbound(s)
	setState("running")
	return nil
}

// inboundPorts 为被控端入站转发端口：ADB 与易控服务。
var inboundPorts = []int{5555, 25166}

// startInbound 在 tsnet 节点上监听入站端口并转发到本机回环。
func startInbound(s *tsnet.Server) {
	for _, port := range inboundPorts {
		ln, err := s.Listen("tcp", fmt.Sprintf(":%d", port))
		if err != nil {
			stageLog(fmt.Sprintf("入站转发监听失败：端口 %d，原因：%s", port, err.Error()))
			continue
		}
		mu.Lock()
		if old, ok := inbound[port]; ok {
			old.Close()
		}
		inbound[port] = ln
		mu.Unlock()
		stageLog(fmt.Sprintf("入站转发已监听：节点端口 %d → 本机 127.0.0.1:%d", port, port))
		go acceptInbound(ln, port)
	}
}

func acceptInbound(ln net.Listener, port int) {
	for {
		client, err := ln.Accept()
		if err != nil {
			return
		}
		stageLog(fmt.Sprintf("入站连接：端口 %d，来源 %s", port, client.RemoteAddr().String()))
		go func() {
			defer client.Close()
			local, err := net.DialTimeout("tcp",
				fmt.Sprintf("127.0.0.1:%d", port), 10*time.Second)
			if err != nil {
				stageLog(fmt.Sprintf("入站转发连接本机失败：端口 %d，原因：%s", port, err.Error()))
				return
			}
			defer local.Close()
			pipeBoth(client, local, fmt.Sprintf("入站转发端口 %d", port))
		}()
	}
}

// pipeBoth 双向转发并记录两方向字节数。任一方向结束时半关闭对端
// 写方向，避免一端先关导致另一方向数据被截断；两方向都结束后
// 记录字节数，便于区分连接未建立、授权等待与数据停滞。
func pipeBoth(a, b net.Conn, label string) {
	type result struct {
		dir string
		n   int64
		err error
	}
	done := make(chan result, 2)
	copyDir := func(dst, src net.Conn, dir string) {
		n, err := io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = cw.CloseWrite()
		}
		done <- result{dir, n, err}
	}
	go copyDir(b, a, "入→本机")
	go copyDir(a, b, "本机→入")
	r1 := <-done
	r2 := <-done
	stageLog(fmt.Sprintf("%s结束：%s %d 字节，%s %d 字节",
		label, r1.dir, r1.n, r2.dir, r2.n))
}

// closeInboundLocked 关闭全部入站监听，调用方须持有 mu。
func closeInboundLocked() {
	for port, ln := range inbound {
		ln.Close()
		delete(inbound, port)
	}
}

// cleanupAfterFailure 释放启动失败的节点与转发，状态回 stopped 以便重试。
func cleanupAfterFailure(s *tsnet.Server) {
	mu.Lock()
	if server == s {
		server = nil
	}
	authURL = ""
	for port, ln := range forwards {
		ln.Close()
		delete(forwards, port)
	}
	closeInboundLocked()
	mu.Unlock()
	_ = s.Close()
	setState("stopped")
}

func pollAuthURL(ctx context.Context, s *tsnet.Server) {
	stageLog("阶段：开始轮询节点状态与登录链接")
	lastBackend := ""
	lastErr := ""
	lastErrAt := time.Time{}
	logErr := func(stage string, err error) {
		// 同一错误 15 秒内只记一次，避免刷屏掩盖阶段信息
		if err.Error() == lastErr && time.Since(lastErrAt) < 15*time.Second {
			return
		}
		lastErr = err.Error()
		lastErrAt = time.Now()
		stageLog("阶段：" + stage + "失败：" + err.Error())
	}
	for {
		select {
		case <-ctx.Done():
			stageLog("阶段：状态轮询结束")
			return
		case <-time.After(1 * time.Second):
		}
		lc, err := s.LocalClient()
		if err != nil {
			logErr("获取 LocalClient", err)
			continue
		}
		statusCtx, statusCancel := context.WithTimeout(ctx, 5*time.Second)
		st, err := lc.Status(statusCtx)
		statusCancel()
		if err != nil {
			logErr("获取节点状态", err)
			continue
		}
		if st.BackendState != lastBackend {
			lastBackend = st.BackendState
			stageLog("阶段：后端状态 " + st.BackendState)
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
	authURL = ""
	for port, ln := range forwards {
		ln.Close()
		delete(forwards, port)
	}
	closeInboundLocked()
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

// Detail 返回节点状态详情（状态、自身私网地址、最近错误），
// 供应用内日志页展示；不含登录链接与 auth key。
func Detail() string {
	mu.Lock()
	s := server
	st := state
	le := lastError
	mu.Unlock()
	ips := ""
	if s != nil {
		v4, v6 := s.TailscaleIPs()
		parts := []string{}
		if v4.IsValid() {
			parts = append(parts, v4.String())
		}
		if v6.IsValid() {
			parts = append(parts, v6.String())
		}
		ips = strings.Join(parts, ", ")
	}
	return fmt.Sprintf("state=%s\nselfIPs=%s\nlastError=%s", st, ips, le)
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
	// 拨号过程必须留日志：此前失败静默返回，Java 侧只看到连接超时，
	// 无法区分对端未入网、端口未监听与中继不通。
	stageLog("隧道拨号开始：目标 " + target)
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	remote, err := s.Dial(ctx, "tcp", target)
	cancel()
	if err != nil {
		setLastError(err)
		stageLog("隧道拨号失败：目标 " + target + "，原因：" + err.Error())
		return
	}
	stageLog("隧道拨号成功：目标 " + target)
	defer remote.Close()
	pipeBoth(client, remote, "隧道转发 "+target)
}
