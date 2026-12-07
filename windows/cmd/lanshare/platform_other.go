//go:build !windows

package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
)

// Linux/macOS versions, used for development and CI tests. The window is opened in a
// browser (or not at all with -no-window); native dialogs aren't available.

func platformName() string { return "other" }
func hasConsole() bool     { return true }

func openWindow(url, _ string) error {
	if err := exec.Command("xdg-open", url).Start(); err != nil {
		fmt.Println("Open this in a browser:", url)
	}
	return nil
}

// openCastWindow: elsewhere (tests), the viewer is opened by the test itself.
func openCastWindow(url string) error {
	fmt.Println("Cast viewer:", url)
	return nil
}

var errUnsupported = errors.New("only available on Windows")

func pickFiles() ([]string, error) { return nil, errUnsupported }
func pickFolder() (string, error)  { return "", errUnsupported }
func allowFirewall() error         { return errUnsupported }
func autostartEnabled() bool       { return false }
func focusOwnWindow() bool         { return false }
func closeOwnWindows()             {}
func setAutostart(bool) error      { return errUnsupported }

func openPath(p string, _ bool) error { return exec.Command("xdg-open", p).Start() }

func openURL(u string) error { return exec.Command("xdg-open", u).Start() }

func showError(msg string) { fmt.Fprintln(os.Stderr, "LAN Share:", msg) }
