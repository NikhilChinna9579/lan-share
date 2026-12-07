package main

import (
	"log"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"time"
	"unsafe"

	webview2 "github.com/jchv/go-webview2"
)

/*
LAN Share's own windows: the same screens as before, shown inside LAN Share itself with
WebView2 (the Edge engine built into Windows 10 and 11, as Outlook and Teams use) instead
of launching Edge. One program, its own window and taskbar icon. Closing a window leaves
LAN Share running in the tray. If WebView2 isn't there (rare), Edge's app window is used.
*/

type uiWindow struct {
	mu   sync.Mutex
	hwnd uintptr
	w    webview2.WebView
	full *fullState
}

type fullState struct {
	style, exStyle uintptr
	rect           rect
}

type rect struct{ Left, Top, Right, Bottom int32 }

type monitorInfo struct {
	CbSize    uint32
	RcMonitor rect
	RcWork    rect
	DwFlags   uint32
}

var (
	mainWin, castWin uiWindow
	webviewMissing   bool // tried once and WebView2 wasn't there: Edge from then on

	pGetWindowLongPtr = user32.NewProc("GetWindowLongPtrW")
	pSetWindowLongPtr = user32.NewProc("SetWindowLongPtrW")
	pGetWindowRect    = user32.NewProc("GetWindowRect")
	pMonitorFromWin   = user32.NewProc("MonitorFromWindow")
	pGetMonitorInfo   = user32.NewProc("GetMonitorInfoW")
	pShowWindowWV     = user32.NewProc("ShowWindow")
	pIsIconic         = user32.NewProc("IsIconic")
	pSetForeground    = user32.NewProc("SetForegroundWindow")
	pSendMessageWV    = user32.NewProc("SendMessageW")
	pPostMessageWV    = user32.NewProc("PostMessageW")
)

const (
	gwlStyle         = ^uintptr(15) // -16
	gwlExStyle       = ^uintptr(19) // -20
	wsOverlappedWin  = 0x00CF0000
	wsExWindowEdge   = 0x00000100
	swpFrameChanged  = 0x0020
	swpNoOwnerZOrder = 0x0200
	monitorNearest   = 2
	swRestore        = 9
	swShow           = 5
	wmSetIcon        = 0x0080
)

// focus brings an open window forward. false if there isn't one.
func (u *uiWindow) focus() bool {
	u.mu.Lock()
	h := u.hwnd
	u.mu.Unlock()
	if h == 0 {
		return false
	}
	if r, _, _ := pIsIconic.Call(h); r != 0 {
		pShowWindowWV.Call(h, swRestore)
	} else {
		pShowWindowWV.Call(h, swShow)
	}
	pSetForeground.Call(h)
	return true
}

// close closes an open window (as its × would).
func (u *uiWindow) close() {
	u.mu.Lock()
	h := u.hwnd
	u.mu.Unlock()
	if h != 0 {
		pPostMessageWV.Call(h, wmClose, 0, 0)
	}
}

// setFull makes the window cover the whole screen, without a frame (on) or puts it back.
// Runs on the window's own thread.
func (u *uiWindow) setFull(on bool) {
	h := u.hwnd
	if h == 0 || (on == (u.full != nil)) {
		return
	}
	if on {
		st, _, _ := pGetWindowLongPtr.Call(h, gwlStyle)
		ex, _, _ := pGetWindowLongPtr.Call(h, gwlExStyle)
		var r rect
		pGetWindowRect.Call(h, uintptr(unsafe.Pointer(&r)))
		u.full = &fullState{style: st, exStyle: ex, rect: r}
		mon, _, _ := pMonitorFromWin.Call(h, monitorNearest)
		mi := monitorInfo{CbSize: uint32(unsafe.Sizeof(monitorInfo{}))}
		pGetMonitorInfo.Call(mon, uintptr(unsafe.Pointer(&mi)))
		pSetWindowLongPtr.Call(h, gwlStyle, st&^wsOverlappedWin)
		pSetWindowLongPtr.Call(h, gwlExStyle, ex&^wsExWindowEdge)
		m := mi.RcMonitor
		pSetWindowPos.Call(h, 0, uintptr(m.Left), uintptr(m.Top), uintptr(m.Right-m.Left), uintptr(m.Bottom-m.Top), swpFrameChanged|swpNoZOrder|swpNoOwnerZOrder)
		return
	}
	f := u.full
	u.full = nil
	pSetWindowLongPtr.Call(h, gwlStyle, f.style)
	pSetWindowLongPtr.Call(h, gwlExStyle, f.exStyle)
	r := f.rect
	pSetWindowPos.Call(h, 0, uintptr(r.Left), uintptr(r.Top), uintptr(r.Right-r.Left), uintptr(r.Bottom-r.Top), swpFrameChanged|swpNoZOrder|swpNoOwnerZOrder)
}

// webviewDir is WebView2's own data (cache, settings), apart from the user's browser.
func webviewDir() string { return filepath.Join(os.Getenv("LocalAppData"), "LanShare", "webview") }

// show opens [url] in a LAN Share window (or brings the open one forward). [fallback] is
// used if WebView2 isn't on this PC.
func (u *uiWindow) show(url, title string, width, height uint, full bool, fallback func() error) error {
	if u.focus() {
		u.navigate(url)
		return nil
	}
	if webviewMissing {
		return fallback()
	}
	// The same switches for every LAN Share window (WebView2 wants them alike): sound may start
	// without a click (the cast viewer), no translate offers.
	os.Setenv("WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS", "--autoplay-policy=no-user-gesture-required --disable-features=Translate")
	started := make(chan bool, 1)
	go func() {
		runtime.LockOSThread() // a window lives on one thread, with its own message loop
		defer runtime.UnlockOSThread()
		w := webview2.NewWithOptions(webview2.WebViewOptions{
			AutoFocus: true,
			DataPath:  webviewDir(),
			WindowOptions: webview2.WindowOptions{
				Title: title, Width: width, Height: height, Center: true,
			},
		})
		if w == nil { // no WebView2 runtime
			started <- false
			return
		}
		h := uintptr(w.Window())
		if ic := loadAppIcon(); ic != 0 {
			pSendMessageWV.Call(h, wmSetIcon, 0, ic) // small
			pSendMessageWV.Call(h, wmSetIcon, 1, ic) // big
		}
		u.mu.Lock()
		u.hwnd, u.w = h, w
		u.mu.Unlock()
		// The page can ask for full screen (the cast viewer's button, F11 and Esc)
		_ = w.Bind("lanshareFullscreen", func(on bool) bool { u.setFull(on); return u.full != nil })
		_ = w.Bind("lanshareWindow", func() string { return "webview2" })
		if full {
			u.setFull(true)
		}
		w.Navigate(url)
		started <- true
		log.Printf("window: %s open (webview2)", title)
		w.Run() // until the window is closed
		u.mu.Lock()
		u.hwnd, u.w, u.full = 0, nil, nil
		u.mu.Unlock()
		w.Destroy()
		log.Printf("window: %s closed (LAN Share keeps running in the tray)", title)
	}()
	if <-started {
		return nil
	}
	webviewMissing = true
	log.Printf("window: WebView2 isn't available here, using Edge")
	return fallback()
}

// navigate points an open window at [url] (e.g. a newer cast).
func (u *uiWindow) navigate(url string) {
	u.mu.Lock()
	w := u.w
	u.mu.Unlock()
	if w != nil {
		w.Dispatch(func() { w.Navigate(url) })
	}
}

// focusOwnWindow brings LAN Share's main window forward if it's open.
func focusOwnWindow() bool { return mainWin.focus() }

// closeOwnWindows closes LAN Share's windows (quitting), waiting a moment for them to go.
func closeOwnWindows() {
	mainWin.close()
	castWin.close()
	for i := 0; i < 40; i++ {
		mainWin.mu.Lock()
		castWin.mu.Lock()
		open := mainWin.hwnd != 0 || castWin.hwnd != 0
		castWin.mu.Unlock()
		mainWin.mu.Unlock()
		if !open {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
}
