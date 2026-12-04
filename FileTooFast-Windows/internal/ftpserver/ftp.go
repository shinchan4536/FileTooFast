package ftpserver

import (
	"bufio"
	"crypto/subtle"
	"fmt"
	"io"
	"net"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const DefaultPort = 2121

type Server struct {
	root     string
	pin      string
	publicIP string

	mu       sync.Mutex
	listener net.Listener
	closed   bool
}

func New(rootDir, pin, publicIP string) (*Server, error) {
	abs, err := filepath.Abs(rootDir)
	if err != nil {
		return nil, err
	}
	return &Server{
		root:     abs,
		pin:      pin,
		publicIP: publicIP,
	}, nil
}

func (s *Server) SetPublicIP(ip string) {
	s.mu.Lock()
	s.publicIP = ip
	s.mu.Unlock()
}

func (s *Server) getPublicIP(conn net.Conn) string {
	s.mu.Lock()
	ip := s.publicIP
	s.mu.Unlock()
	if ip != "" && ip != "127.0.0.1" {
		return ip
	}
	if tcp, ok := conn.LocalAddr().(*net.TCPAddr); ok && tcp.IP != nil {
		if v4 := tcp.IP.To4(); v4 != nil {
			return v4.String()
		}
	}
	return "127.0.0.1"
}

func (s *Server) Start(port int) error {
	ln, err := net.Listen("tcp4", fmt.Sprintf("0.0.0.0:%d", port))
	if err != nil {
		return err
	}
	s.mu.Lock()
	s.listener = ln
	s.closed = false
	s.mu.Unlock()

	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				s.mu.Lock()
				closed := s.closed
				s.mu.Unlock()
				if closed {
					return
				}
				continue
			}
			go s.handleConn(conn)
		}
	}()
	return nil
}

func (s *Server) Stop() {
	s.mu.Lock()
	s.closed = true
	ln := s.listener
	s.listener = nil
	s.mu.Unlock()
	if ln != nil {
		_ = ln.Close()
	}
}

type ftpSession struct {
	server   *Server
	conn     net.Conn
	writer   *bufio.Writer
	authed   bool
	username string
	cwd      string // virtual unix path starting with "/"
	pasvLn   net.Listener
	restOff  int64
}

func (s *Server) handleConn(conn net.Conn) {
	defer conn.Close()
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.SetNoDelay(true)
	}

	sess := &ftpSession{
		server: s,
		conn:   conn,
		writer: bufio.NewWriter(conn),
		cwd:    "/",
	}
	defer sess.closePasv()

	sess.reply(220, "FileTooFast Read-Only FTP Server Ready")
	scanner := bufio.NewScanner(conn)
	scanner.Buffer(make([]byte, 8192), 64*1024)

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		cmd, arg, _ := strings.Cut(line, " ")
		cmd = strings.ToUpper(strings.TrimSpace(cmd))
		arg = strings.TrimSpace(arg)

		switch cmd {
		case "USER":
			sess.username = arg
			sess.authed = false
			sess.reply(331, "Enter the 8-digit FileTooFast PIN as password")
		case "PASS":
			if subtle.ConstantTimeCompare([]byte(arg), []byte(s.pin)) == 1 {
				sess.authed = true
				sess.reply(230, "Login successful")
			} else {
				sess.authed = false
				sess.reply(530, "Invalid PIN")
			}
		case "QUIT":
			sess.reply(221, "Goodbye")
			return
		case "SYST":
			sess.reply(215, "UNIX Type: L8")
		case "FEAT":
			sess.writeRaw("211-Features:\r\n UTF8\r\n SIZE\r\n MDTM\r\n REST STREAM\r\n PASV\r\n EPSV\r\n MLST type*;size*;modify*;\r\n MLSD\r\n211 End\r\n")
		case "OPTS":
			if strings.EqualFold(arg, "UTF8 ON") {
				sess.reply(200, "UTF8 enabled")
			} else {
				sess.reply(200, "OK")
			}
		case "NOOP":
			sess.reply(200, "OK")
		case "TYPE":
			sess.reply(200, "Type set to "+arg)
		default:
			if !sess.authed {
				sess.reply(530, "Please log in with USER and PASS (PIN)")
				continue
			}
			sess.handleAuthed(cmd, arg)
		}
	}
}

func (sess *ftpSession) handleAuthed(cmd, arg string) {
	switch cmd {
	case "PWD", "XPWD":
		sess.reply(257, fmt.Sprintf("\"%s\" is current directory", sess.cwd))
	case "CWD":
		targetVirt := sess.resolveVirtual(arg)
		realPath, ok := sess.toRealPath(targetVirt)
		if !ok {
			sess.reply(550, "Access denied")
			return
		}
		info, err := os.Stat(realPath)
		if err != nil || !info.IsDir() {
			sess.reply(550, "Directory not found")
			return
		}
		sess.cwd = targetVirt
		sess.reply(250, "Directory changed to "+sess.cwd)
	case "CDUP":
		if sess.cwd != "/" {
			sess.cwd = path.Dir(sess.cwd)
			if !strings.HasPrefix(sess.cwd, "/") {
				sess.cwd = "/"
			}
		}
		sess.reply(250, "Directory changed to "+sess.cwd)
	case "PASV":
		sess.openPasv(false)
	case "EPSV":
		sess.openPasv(true)
	case "REST":
		off, err := strconv.ParseInt(arg, 10, 64)
		if err != nil || off < 0 {
			sess.reply(501, "Invalid restart offset")
			return
		}
		sess.restOff = off
		sess.reply(350, fmt.Sprintf("Restarting at %d", off))
	case "SIZE":
		realPath, ok := sess.toRealPath(sess.resolveVirtual(arg))
		if !ok {
			sess.reply(550, "File not found")
			return
		}
		info, err := os.Stat(realPath)
		if err != nil || info.IsDir() {
			sess.reply(550, "Not a regular file")
			return
		}
		sess.reply(213, strconv.FormatInt(info.Size(), 10))
	case "MDTM":
		realPath, ok := sess.toRealPath(sess.resolveVirtual(arg))
		if !ok {
			sess.reply(550, "File not found")
			return
		}
		info, err := os.Stat(realPath)
		if err != nil {
			sess.reply(550, "Not found")
			return
		}
		sess.reply(213, info.ModTime().UTC().Format("20060102150405"))
	case "LIST":
		// Strip common flags like "-la" or "-a"
		cleanArg := arg
		if strings.HasPrefix(cleanArg, "-") {
			_, after, found := strings.Cut(cleanArg, " ")
			if found {
				cleanArg = strings.TrimSpace(after)
			} else {
				cleanArg = ""
			}
		}
		sess.handleList(cleanArg, false, false)
	case "NLST":
		sess.handleList(arg, true, false)
	case "MLSD":
		sess.handleList(arg, false, true)
	case "MLST":
		virt := sess.resolveVirtual(arg)
		realPath, ok := sess.toRealPath(virt)
		if !ok {
			sess.reply(550, "Not found")
			return
		}
		info, err := os.Stat(realPath)
		if err != nil {
			sess.reply(550, "Not found")
			return
		}
		fact := formatMLSDLine(info.Name(), info)
		sess.writeRaw(fmt.Sprintf("250-Listing %s\r\n %s250 End\r\n", virt, fact))
	case "RETR":
		sess.handleRetr(arg)
	case "STOR", "APPE", "STOU", "DELE", "RMD", "XRMD", "MKD", "XMKD", "RNFR", "RNTO":
		sess.reply(550, "Read-only server")
	default:
		sess.reply(502, "Command not implemented")
	}
}

func (sess *ftpSession) openPasv(extended bool) {
	sess.closePasv()
	ln, err := net.Listen("tcp4", "0.0.0.0:0")
	if err != nil {
		sess.reply(425, "Could not open passive port")
		return
	}
	sess.pasvLn = ln
	port := ln.Addr().(*net.TCPAddr).Port
	if extended {
		sess.reply(229, fmt.Sprintf("Entering Extended Passive Mode (|||%d|)", port))
		return
	}
	ip := sess.server.getPublicIP(sess.conn)
	parts := strings.Split(ip, ".")
	if len(parts) != 4 {
		parts = []string{"127", "0", "0", "1"}
	}
	sess.reply(227, fmt.Sprintf("Entering Passive Mode (%s,%s,%s,%s,%d,%d)",
		parts[0], parts[1], parts[2], parts[3], port/256, port%256))
}

func (sess *ftpSession) closePasv() {
	if sess.pasvLn != nil {
		_ = sess.pasvLn.Close()
		sess.pasvLn = nil
	}
}

func (sess *ftpSession) acceptDataConn() (net.Conn, error) {
	if sess.pasvLn == nil {
		return nil, fmt.Errorf("no passive listener")
	}
	if tcpLn, ok := sess.pasvLn.(*net.TCPListener); ok {
		_ = tcpLn.SetDeadline(time.Now().Add(20 * time.Second))
	}
	conn, err := sess.pasvLn.Accept()
	sess.closePasv()
	if err != nil {
		return nil, err
	}
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.SetNoDelay(true)
	}
	return conn, nil
}

func (sess *ftpSession) handleList(arg string, namesOnly, mlsd bool) {
	virt := sess.resolveVirtual(arg)
	realPath, ok := sess.toRealPath(virt)
	if !ok {
		sess.reply(550, "Access denied")
		return
	}
	info, err := os.Stat(realPath)
	if err != nil {
		sess.reply(550, "Path not found")
		return
	}

	var entries []os.FileInfo
	if info.IsDir() {
		dirEntries, err := os.ReadDir(realPath)
		if err != nil {
			sess.reply(550, "Could not read directory")
			return
		}
		for _, de := range dirEntries {
			if fi, err := de.Info(); err == nil {
				entries = append(entries, fi)
			}
		}
		sort.Slice(entries, func(i, j int) bool {
			if entries[i].IsDir() != entries[j].IsDir() {
				return entries[i].IsDir()
			}
			return strings.ToLower(entries[i].Name()) < strings.ToLower(entries[j].Name())
		})
	} else {
		entries = []os.FileInfo{info}
	}

	sess.reply(150, "Opening data connection for directory listing")
	dataConn, err := sess.acceptDataConn()
	if err != nil {
		sess.reply(425, "Could not open data connection")
		return
	}
	defer dataConn.Close()

	bw := bufio.NewWriter(dataConn)
	for _, fi := range entries {
		switch {
		case mlsd:
			_, _ = bw.WriteString(formatMLSDLine(fi.Name(), fi))
		case namesOnly:
			_, _ = bw.WriteString(fi.Name() + "\r\n")
		default:
			_, _ = bw.WriteString(formatUnixListLine(fi))
		}
	}
	_ = bw.Flush()
	sess.reply(226, "Directory transfer complete")
}

func (sess *ftpSession) handleRetr(arg string) {
	realPath, ok := sess.toRealPath(sess.resolveVirtual(arg))
	if !ok {
		sess.reply(550, "Access denied")
		return
	}
	f, err := os.Open(realPath)
	if err != nil {
		sess.reply(550, "File not found")
		return
	}
	defer f.Close()

	info, err := f.Stat()
	if err != nil || info.IsDir() {
		sess.reply(550, "Not a regular file")
		return
	}

	if sess.restOff > 0 {
		if _, err := f.Seek(sess.restOff, io.SeekStart); err != nil {
			sess.restOff = 0
			sess.reply(550, "Seek failed")
			return
		}
		sess.restOff = 0
	}

	sess.reply(150, fmt.Sprintf("Opening binary mode data connection (%d bytes)", info.Size()))
	dataConn, err := sess.acceptDataConn()
	if err != nil {
		sess.reply(425, "Could not open data connection")
		return
	}
	defer dataConn.Close()

	// Direct io.Copy leverages Windows TransmitFile / ReadFrom on *net.TCPConn without pinning SO_SNDBUF.
	if _, err := io.Copy(dataConn, f); err != nil {
		sess.reply(426, "Connection closed; transfer aborted")
		return
	}
	sess.reply(226, "Transfer complete")
}

func (sess *ftpSession) resolveVirtual(arg string) string {
	if arg == "" {
		return sess.cwd
	}
	clean := strings.ReplaceAll(arg, "\\", "/")
	if strings.HasPrefix(clean, "/") {
		return path.Clean(clean)
	}
	return path.Clean(path.Join(sess.cwd, clean))
}

func (sess *ftpSession) toRealPath(virt string) (string, bool) {
	rel := strings.TrimPrefix(path.Clean("/"+virt), "/")
	candidate := filepath.Join(sess.server.root, filepath.FromSlash(rel))
	abs, err := filepath.Abs(candidate)
	if err != nil {
		return "", false
	}
	r, err := filepath.Rel(sess.server.root, abs)
	if err != nil || strings.HasPrefix(r, "..") {
		return "", false
	}
	return abs, true
}

func formatMLSDLine(name string, fi os.FileInfo) string {
	kind := "file"
	if fi.IsDir() {
		kind = "dir"
	}
	return fmt.Sprintf("type=%s;size=%d;modify=%s; %s\r\n",
		kind, fi.Size(), fi.ModTime().UTC().Format("20060102150405"), name)
}

func formatUnixListLine(fi os.FileInfo) string {
	perms := "-r--r--r--"
	if fi.IsDir() {
		perms = "dr-xr-xr-x"
	}
	mod := fi.ModTime().UTC()
	var timeField string
	if time.Since(mod) > 180*24*time.Hour {
		timeField = mod.Format("Jan _2  2006")
	} else {
		timeField = mod.Format("Jan _2 15:04")
	}
	return fmt.Sprintf("%s 1 owner group %13d %s %s\r\n", perms, fi.Size(), timeField, fi.Name())
}

func (sess *ftpSession) reply(code int, msg string) {
	sess.writeRaw(fmt.Sprintf("%d %s\r\n", code, msg))
}

func (sess *ftpSession) writeRaw(raw string) {
	_, _ = sess.writer.WriteString(raw)
	_ = sess.writer.Flush()
}
