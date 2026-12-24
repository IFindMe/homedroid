// Command terminal serves the dashboard's web terminal on a loopback port
// (see terminal.go) and keeps a short log of sessions (see sessions.go).
package main

import (
	"flag"
	"log"
	"os"
	"os/signal"
	"syscall"
)

var (
	listen  = flag.String("listen", "127.0.0.1:0", "loopback address for the web terminal (token in $HOMEDROID_TERMINAL_TOKEN)")
	home    = flag.String("home", ".", "working directory for sessions")
	shell   = flag.String("shell", "/system/bin/sh", "shell for sessions")
	logPath = flag.String("session-log", "", "file to append one JSON line per session to")
)

func main() {
	flag.Parse()
	log.SetFlags(0)
	// Android starts app processes with SIGHUP ignored, and ignored signals are inherited
	// through exec: shells would then survive their hangup. Handling it here (and doing
	// nothing) gives children the default action back.
	signal.Notify(make(chan os.Signal, 1), syscall.SIGHUP)
	serveTerminal(*listen, os.Getenv("HOMEDROID_TERMINAL_TOKEN"))
}
