package server

import (
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
)

func renderLoginPage(w http.ResponseWriter, errMsg string) {
	errHTML := ""
	if errMsg != "" {
		errHTML = `<p class="error">` + esc(errMsg) + `</p>`
	}
	page := `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="color-scheme" content="dark"><title>FileTooFast · Connect</title>
<style>*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif}main{width:min(100%,420px);padding:30px;background:#0f1110;border:1px solid #272f2a;border-radius:22px}.eyebrow{color:#00e676;font-size:12px;font-weight:800;letter-spacing:.14em}h1{font-size:26px;margin:10px 0 8px}p{color:#aeb9b1;line-height:1.5;margin:0}label{display:block;margin:22px 0 8px;color:#9ba79f;font-size:11px;font-weight:800;letter-spacing:.1em}input{width:100%;padding:16px;border-radius:13px;border:1px solid #344139;background:#080a08;color:#fff;font-size:24px;letter-spacing:.22em;outline:none}input:focus{border-color:#00e676;box-shadow:0 0 0 3px #00e67622}button{width:100%;margin-top:16px;padding:16px;border:0;border-radius:13px;background:#00e676;color:#001b0c;font-size:14px;font-weight:800;letter-spacing:.06em;cursor:pointer}button:hover{background:#1aff8c}.error{margin-top:14px;color:#ff6b6b;font-size:13px}.foot{margin-top:20px;font-size:11px;color:#6f7d74;letter-spacing:.06em}</style></head>
<body><main><div class="eyebrow">FILETOOFAST</div><h1>Connect to Windows PC</h1><p>Enter the 8-digit PIN shown in FileTooFast, or scan the QR code on your PC.</p><form method="post" action="/login"><label for="pin">ACCESS PIN</label><input id="pin" name="pin" type="password" inputmode="numeric" pattern="[0-9]{8}" maxlength="8" autocomplete="one-time-code" required autofocus><button type="submit">CONNECT</button></form>` + errHTML + `<div class="foot">LOCAL WI-FI HTTP · READ-ONLY SHARING</div></main></body></html>`

	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write([]byte(page))
}

func (s *Server) renderDirectoryPage(w http.ResponseWriter, dirPath string, segs []string) {
	rootTitle := filepath.Base(strings.TrimRight(s.root, `\/`))
	if rootTitle == "" || rootTitle == "." {
		rootTitle = s.root
	}
	title := rootTitle
	if len(segs) > 0 {
		title = segs[len(segs)-1]
	}

	entries, _ := os.ReadDir(dirPath)
	type item struct {
		name  string
		isDir bool
		size  int64
	}
	var items []item
	for _, de := range entries {
		fi, err := de.Info()
		if err != nil {
			continue
		}
		items = append(items, item{
			name:  de.Name(),
			isDir: de.IsDir(),
			size:  fi.Size(),
		})
	}
	sort.Slice(items, func(i, j int) bool {
		if items[i].isDir != items[j].isDir {
			return items[i].isDir
		}
		return strings.ToLower(items[i].name) < strings.ToLower(items[j].name)
	})

	var crumbs strings.Builder
	if len(segs) == 0 {
		crumbs.WriteString(`<span class="crumb current">` + esc(rootTitle) + `</span>`)
	} else {
		crumbs.WriteString(`<a class="crumb" href="/">` + esc(rootTitle) + `</a>`)
		for i, seg := range segs {
			crumbs.WriteString(`<span class="sep">/</span>`)
			if i == len(segs)-1 {
				crumbs.WriteString(`<span class="crumb current">` + esc(seg) + `</span>`)
			} else {
				crumbs.WriteString(`<a class="crumb" href="` + buildURLPath(segs[:i+1], true) + `">` + esc(seg) + `</a>`)
			}
		}
	}

	folderIcon := `<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z"/></svg>`
	fileIcon := `<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>`
	upIcon := `<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 14 4 9 9 4"/><path d="M20 20v-7a4 4 0 0 0-4-4H4"/></svg>`
	dlIcon := `<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>`
	saveDirIcon := `<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"><path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z"/><line x1="12" y1="11" x2="12" y2="17"/><polyline points="9 14 12 17 15 14"/></svg>`

	var rows strings.Builder
	if len(segs) > 0 {
		parentHref := buildURLPath(segs[:len(segs)-1], true)
		rows.WriteString(`<a class="row" href="` + parentHref + `"><span class="icon-box parent-icon">` + upIcon + `</span><span class="item-main"><span class="item-name">.. Parent folder</span><span class="item-sub">Go up one level</span></span><span class="action-pill">BACK</span></a>`)
	}

	dirCount, fileCount := 0, 0
	for _, it := range items {
		childSegs := append(append([]string{}, segs...), it.name)
		href := buildURLPath(childSegs, it.isDir)
		icon, iconCls, sub, action := fileIcon, "file-icon", formatBytes(it.size), "DOWNLOAD"
		playHTML := ""
		if it.isDir {
			dirCount++
			icon, iconCls, sub, action = folderIcon, "folder-icon", "Folder", "OPEN"
		} else {
			fileCount++
			if isMediaFile(it.name) {
				playHTML = `<a class="play-pill" href="` + href + `?play=1">PLAY</a>`
			}
		}
		rows.WriteString(`<div class="row file-row" data-name="` + esc(strings.ToLower(it.name)) + `">`)
		rows.WriteString(`<a class="row-main" href="` + href + `"><span class="icon-box ` + iconCls + `">` + icon + `</span>`)
		rows.WriteString(`<span class="item-main"><span class="item-name">` + esc(it.name) + `</span><span class="item-sub">` + esc(sub) + `</span></span>`)
		rows.WriteString(`<span class="action-pill">` + action + `</span></a>` + playHTML + `</div>`)
	}

	summary := fmt.Sprintf("%d folders · %d files", dirCount, fileCount)
	if dirCount == 0 && fileCount == 0 {
		summary = "Empty folder"
	}

	htmlOut := `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="color-scheme" content="dark"><title>` + esc(title) + ` · FileTooFast</title>
<style>
*{box-sizing:border-box}body{margin:0;min-height:100vh;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif}
.wrap{max-width:940px;margin:0 auto;padding:24px 18px 42px}
.topbar{display:flex;align-items:flex-start;justify-content:space-between;gap:14px;flex-wrap:wrap;margin-bottom:20px}
.eyebrow{color:#00e676;font-size:11px;font-weight:800;letter-spacing:.15em;margin-bottom:6px}
h1{margin:0;font-size:26px;overflow-wrap:anywhere}
.top-actions{display:flex;align-items:center;gap:10px}
.pill{display:inline-flex;align-items:center;gap:7px;padding:8px 13px;border-radius:999px;background:#0a301e;border:1px solid #272f2a;color:#00e676;font-size:11px;font-weight:800;letter-spacing:.08em}
.dot{width:8px;height:8px;border-radius:50%;background:#00e676}
.logout{padding:8px 13px;border-radius:999px;background:#181c19;border:1px solid #272f2a;color:#b1bcb4;font-size:12px;font-weight:700;text-decoration:none}
.logout:hover{border-color:#ff5252;color:#ff7777}
.card{background:#0f1110;border:1px solid #272f2a;border-radius:20px;padding:18px;margin-bottom:16px}
.crumbs{display:flex;align-items:center;flex-wrap:wrap;gap:6px;margin-bottom:14px;font-size:13px}
.crumb{color:#b1bcb4;text-decoration:none;padding:5px 10px;border-radius:9px;background:#181c19;border:1px solid #272f2a}
.crumb.current{color:#00e676;background:#0a301e;border-color:#1e4a33;font-weight:700}
.sep{color:#5b6960}
.toolbar{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
.search{flex:1 1 200px;padding:12px 14px;border-radius:12px;border:1px solid #2d3831;background:#080a08;color:#fff;font-size:14px;outline:none}
.search:focus{border-color:#00e676}
.btn-group{display:flex;gap:8px;flex-wrap:wrap}
.act-btn{display:inline-flex;align-items:center;justify-content:center;gap:7px;padding:11px 14px;border-radius:12px;font-size:12px;font-weight:800;letter-spacing:.04em;text-decoration:none;white-space:nowrap;cursor:pointer;border:1px solid transparent}
.btn-green{background:#00e676;color:#001b0c}
.btn-green:hover{background:#1aff8c}
.btn-green:disabled{opacity:.55;cursor:wait}
.btn-soft{background:#0a301e;border-color:#1e4a33;color:#00e676}
.btn-soft:hover{background:#10442b}
.btn-dark{background:#181c19;border-color:#2c3630;color:#d6e0d9}
.btn-dark:hover{border-color:#00e676;color:#00e676}
.cond-panel{margin-top:14px;padding:16px;border-radius:15px;background:#0b0f0d;border:1px solid #2a3a30}
.cond-panel.warn{border-color:#5a4618;background:#141108}
.cond-title{font-size:13.5px;font-weight:800;margin:0 0 6px;color:#00e676}
.cond-panel.warn .cond-title{color:#ffd54f}
.cond-desc{font-size:12.5px;color:#b8c4bc;line-height:1.5;margin:0 0 12px}
.step-list{margin:0 0 12px;padding-left:18px;font-size:12.5px;color:#d2dcd5;line-height:1.6}
.code-row{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin:8px 0 12px}
.code-pill{padding:8px 11px;border-radius:9px;background:#050706;border:1px solid #2d3b33;color:#00e676;font-family:ui-monospace,Consolas,monospace;font-size:12.5px;user-select:all;overflow-wrap:anywhere}
.mini-copy{padding:8px 12px;border-radius:9px;border:1px solid #2d3b33;background:#181c19;color:#f4f8f5;font-size:11.5px;font-weight:800;cursor:pointer}
.mini-copy:hover{border-color:#00e676;color:#00e676}
.mini-copy.copied{border-color:#00e676;background:#0a301e;color:#00e676}
.copy-msg{margin:8px 0 12px;padding:9px 12px;border-radius:10px;background:#082416;border:1px solid #1e5739;color:#7df2b2;font-size:12px;font-weight:700;line-height:1.45}
.step-card{padding:11px 13px;border-radius:11px;background:#070a08;border:1px solid #202c25;margin-bottom:10px}
.step-head{font-size:12.5px;font-weight:800;color:#eef5f0;margin-bottom:6px}
.step-num{display:inline-grid;place-items:center;width:20px;height:20px;margin-right:7px;border-radius:50%;background:#00e676;color:#001b0c;font-size:11px;font-weight:900}
.prog-wrap{margin-top:14px;padding:14px;border-radius:14px;background:#090d0b;border:1px solid #24382c}
.prog-head{display:flex;justify-content:space-between;align-items:center;gap:10px;font-size:12.5px;font-weight:700;margin-bottom:8px}
.prog-bar-bg{height:9px;border-radius:999px;background:#1a221d;overflow:hidden}
.prog-bar-fill{height:100%;width:0%;background:#00e676;transition:width .18s}
.prog-meta{margin-top:8px;font-size:12px;color:#93a499;overflow-wrap:anywhere}
.hidden{display:none !important}
.list-head{display:flex;justify-content:space-between;align-items:center;margin-bottom:12px;font-size:11px;font-weight:800;letter-spacing:.1em;color:#829187}
.file-list{display:flex;flex-direction:column;gap:8px}
.row{display:flex;align-items:center;border-radius:14px;background:#141816;border:1px solid #222a25;color:#f4f8f5;text-decoration:none}
.row:hover{background:#1a201d;border-color:#2d523d}
.row-main{display:flex;align-items:center;gap:12px;flex:1;min-width:0;padding:11px 13px;color:inherit;text-decoration:none}
.row>span.icon-box{margin-left:13px}.row>span.item-main{padding:11px 12px}.row>span.action-pill{margin-right:13px}
.icon-box{width:40px;height:40px;flex:0 0 40px;border-radius:11px;display:grid;place-items:center}
.folder-icon{background:#0a301e;color:#00e676}.file-icon{background:#1d2320;color:#b1bcb4}.parent-icon{background:#1d2320;color:#00e676}
.item-main{flex:1;min-width:0;display:flex;flex-direction:column;gap:2px}
.item-name{font-size:14.5px;font-weight:600;overflow-wrap:anywhere}
.item-sub{font-size:12px;color:#829187}
.action-pill{padding:6px 10px;border-radius:9px;font-size:11px;font-weight:800;background:#181c19;border:1px solid #272f2a;color:#b1bcb4}
.play-pill{margin-right:12px;padding:7px 12px;border-radius:9px;font-size:11px;font-weight:800;background:#0a301e;border:1px solid #1e4a33;color:#00e676;text-decoration:none}
.play-pill:hover{background:#00e676;color:#001b0c}
.foot{text-align:center;color:#5b6960;font-size:11px;font-weight:700;letter-spacing:.08em;margin-top:16px}
@media(max-width:640px){.btn-group{width:100%}.act-btn{flex:1 1 auto}.action-pill{display:none}}
</style></head><body><div class="wrap">
<header class="topbar"><div><div class="eyebrow">FILETOOFAST</div><h1>` + esc(title) + `</h1></div>
<div class="top-actions"><span class="pill"><span class="dot"></span>LOCAL · READ-ONLY</span><a class="logout" href="/logout">Sign out</a></div></header>

<section class="card">
  <nav class="crumbs">` + crumbs.String() + `</nav>
  <div class="toolbar">
    <input id="q" class="search" type="search" placeholder="Filter files and folders..." autocomplete="off">
    <div class="btn-group">
      <button id="saveFolderBtn" class="act-btn btn-green" type="button">` + saveDirIcon + `SAVE AS FOLDER</button>
      <a class="act-btn btn-soft" href="?download_zip=1">` + dlIcon + `DOWNLOAD AS ZIP</a>
      <button id="rawSyncBtn" class="act-btn btn-dark" type="button">RAW FOLDER (ALL FILES)</button>
    </div>
  </div>
  <!-- Conditional UI panel: hidden by default, only appears when needed -->
  <div id="condPanel" class="cond-panel hidden"></div>
  <!-- Direct Folder Save Progress -->
  <div id="progWrap" class="prog-wrap hidden">
    <div class="prog-head"><span id="progTitle">Preparing direct folder save...</span><span id="progSpeed"></span></div>
    <div class="prog-bar-bg"><div id="progFill" class="prog-bar-fill"></div></div>
    <div id="progMeta" class="prog-meta"></div>
  </div>
</section>

<section class="card"><div class="list-head"><span>CONTENTS</span><span>` + esc(summary) + `</span></div><div class="file-list">` + rows.String() + `</div></section>
<div class="foot">FILETOOFAST · KERNEL ZERO-COPY LOCAL TRANSFERS</div></div>

<script>
(function(){
  var q = document.getElementById('q');
  var rows = document.querySelectorAll('.file-row');
  if (q) {
    q.addEventListener('input', function(){
      var v = q.value.trim().toLowerCase();
      rows.forEach(function(r){
        r.style.display = !v || (r.getAttribute('data-name') || '').indexOf(v) !== -1 ? '' : 'none';
      });
    });
  }

  var saveFolderBtn = document.getElementById('saveFolderBtn');
  var rawSyncBtn = document.getElementById('rawSyncBtn');
  var condPanel = document.getElementById('condPanel');
  var progWrap = document.getElementById('progWrap');
  var progTitle = document.getElementById('progTitle');
  var progSpeed = document.getElementById('progSpeed');
  var progFill = document.getElementById('progFill');
  var progMeta = document.getElementById('progMeta');

  var cachedManifest = null;
  var transferBusy = false;

  function fmtBytes(b){
    if (b < 1024) return b + ' B';
    var u = ['KB','MB','GB','TB'], v = b, i = -1;
    while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
    return v.toFixed(1) + ' ' + u[i];
  }

  function escHtml(s){
    return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;');
  }

  function hideCond(){
    condPanel.classList.add('hidden');
    condPanel.classList.remove('warn');
    condPanel.innerHTML = '';
  }

  function copyStr(txt, btn, msgText){
    var done = function(){
      if (btn) {
        if (!btn.getAttribute('data-label')) btn.setAttribute('data-label', btn.textContent);
        btn.textContent = 'COPIED ✓';
        btn.classList.add('copied');
        clearTimeout(btn._cpTimer);
        btn._cpTimer = setTimeout(function(){
          btn.textContent = btn.getAttribute('data-label') || 'COPY';
          btn.classList.remove('copied');
        }, 2200);
      }
      var msgBox = document.getElementById('copyMsgBox');
      if (msgBox && msgText) {
        msgBox.textContent = msgText;
        msgBox.classList.remove('hidden');
      }
    };
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(txt).then(done).catch(function(){ fallbackCopy(txt, done); });
    } else {
      fallbackCopy(txt, done);
    }
  }

  function fallbackCopy(txt, cb){
    var ta = document.createElement('textarea');
    ta.value = txt;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand('copy'); } catch(e) {}
    ta.remove();
    if (cb) cb();
  }

  async function scanFolder(){
    if (cachedManifest) return cachedManifest;
    var res = await fetch('?manifest=1', { cache: 'no-store' });
    if (!res.ok) throw new Error('Could not scan folder contents');
    cachedManifest = await res.json();
    return cachedManifest;
  }

  function isChromiumBrowser(){
    var ua = navigator.userAgent || '';
    if (/Android|iPhone|iPad|iPod|Mobile/i.test(ua)) return false;
    return /Chrome|Chromium|Edg\//i.test(ua) && !/Firefox|FxiOS/i.test(ua);
  }

  function showChromeOriginSteps(manifest){
    var origin = window.location.origin;
    var isEdge = /Edg\//i.test(navigator.userAgent || '');
    var browserName = isEdge ? 'Edge' : 'Chrome';
    var flagUrl = isEdge
      ? 'edge://flags/#unsafely-treat-insecure-origin-as-secure'
      : 'chrome://flags/#unsafely-treat-insecure-origin-as-secure';

    var extraRestrictedNote = '';
    if (manifest && manifest.hasRestricted) {
      extraRestrictedNote = '<p class="cond-desc" style="color:#ffd54f"><strong>Note:</strong> This folder contains ' + manifest.restrictedCount + ' system/game file(s) (' + escHtml(manifest.restrictedExts.join(', ')) + '). Direct Folder Save will stream all allowed files straight to disk and auto-bundle any file ' + browserName + ' blocks — or use <strong>Windows Raw Sync</strong> below for 100% raw copy.</p>';
    }

    condPanel.classList.remove('hidden');
    condPanel.classList.toggle('warn', !!(manifest && manifest.hasRestricted));
    condPanel.innerHTML =
      '<div class="cond-title">One-Time Setup Before Direct Folder Transfer</div>' +
      '<p class="cond-desc">Do this <strong>only once</strong> on this PC to allow ' + browserName + ' to save folders directly without ZIP. After you relaunch, <strong>these instructions will not appear again</strong>.</p>' +
      '<div class="step-card">' +
        '<div class="step-head"><span class="step-num">1</span>Open the ' + browserName + ' flag page in a new tab</div>' +
        '<div class="code-row" style="margin:4px 0 0"><span class="code-pill">' + escHtml(flagUrl) + '</span><button id="cpFlagBtn" class="mini-copy" type="button">COPY FLAG URL</button></div>' +
      '</div>' +
      '<div class="step-card">' +
        '<div class="step-head"><span class="step-num">2</span>Paste this PC address into the flag box, set to <strong>Enabled</strong>, and click <strong>Relaunch</strong></div>' +
        '<div class="code-row" style="margin:4px 0 0"><span class="code-pill">' + escHtml(origin) + '</span><button id="cpOrigBtn" class="mini-copy" type="button">COPY LOCAL ADDRESS</button></div>' +
      '</div>' +
      '<div class="step-card" style="margin-bottom:10px">' +
        '<div class="step-head"><span class="step-num">3</span>Return here and click <strong>SAVE AS FOLDER</strong> — pick your destination folder and click <strong>Allow</strong> once.</div>' +
      '</div>' +
      '<div id="copyMsgBox" class="copy-msg hidden"></div>' +
      extraRestrictedNote +
      '<div class="btn-group">' +
        '<a class="act-btn btn-soft" href="?fast_cmd=1">WINDOWS RAW SYNC (.CMD · ZERO ZIP)</a>' +
        '<a class="act-btn btn-dark" href="?download_zip=1">DOWNLOAD AS ZIP64 INSTEAD</a>' +
      '</div>';

    document.getElementById('cpFlagBtn').addEventListener('click', function(){
      copyStr(flagUrl, this, 'Flag URL copied! Open a new tab, paste it in the address bar, and press Enter.');
    });
    document.getElementById('cpOrigBtn').addEventListener('click', function(){
      copyStr(origin, this, 'Local PC address copied! Paste it into the "Insecure origins treated as secure" box, select Enabled, and click Relaunch.');
    });
  }

  function showUnsupportedBrowserPanel(){
    condPanel.classList.remove('hidden');
    condPanel.classList.remove('warn');
    condPanel.innerHTML =
      '<div class="cond-title">Direct Folder Picker Is Not Supported in This Browser</div>' +
      '<p class="cond-desc">Safari, Firefox, and mobile browsers do not expose Chrome\'s <code>showDirectoryPicker()</code> API. Choose one of the instant options below:</p>' +
      '<div class="btn-group">' +
        '<a class="act-btn btn-green" href="?download_zip=1">DOWNLOAD AS UNCOMPRESSED ZIP64</a>' +
        '<a class="act-btn btn-dark" href="?fast_cmd=1">WINDOWS RAW SYNC (.CMD)</a>' +
      '</div>';
  }

  function showRawFolderPanel(){
    var ftpHost = window.location.hostname || '127.0.0.1';
    var ftpUrl = 'ftp://' + ftpHost + ':2121';
    condPanel.classList.remove('hidden');
    condPanel.classList.remove('warn');
    condPanel.innerHTML =
      '<div class="cond-title">Raw Folder Transfer — Zero ZIP, 1x Storage, All Files (.exe / .dll / .ini)</div>' +
      '<p class="cond-desc">Choose either 1-Click Windows Sync (uses built-in Windows <code>curl.exe</code>) or paste the FTP address into Windows File Explorer / macOS Finder (username: <code>filetoofast</code>, password: your 8-digit PIN):</p>' +
      '<div class="code-row"><span class="code-pill">' + escHtml(ftpUrl) + '</span><button id="cpFtpBtn" class="mini-copy" type="button">COPY FTP ADDRESS</button></div>' +
      '<div id="copyMsgBox" class="copy-msg hidden"></div>' +
      '<div class="btn-group">' +
        '<a class="act-btn btn-green" href="?fast_cmd=1">DOWNLOAD 1-CLICK WINDOWS SYNC (.CMD)</a>' +
        '<button id="closeCondBtn" class="act-btn btn-dark" type="button">CLOSE</button>' +
      '</div>';

    document.getElementById('cpFtpBtn').addEventListener('click', function(){
      copyStr(ftpUrl, this, 'FTP address copied! Paste it into Windows File Explorer or macOS Finder (user: filetoofast, password: your 8-digit PIN).');
    });
    document.getElementById('closeCondBtn').addEventListener('click', hideCond);
  }

  async function downloadRestrictedBundle(manifest, blockedPaths){
    if (!blockedPaths || blockedPaths.length === 0) return;
    progMeta.textContent = 'Bundling ' + blockedPaths.length + ' restricted file(s) into uncompressed fallback ZIP...';
    var res = await fetch('/api/restricted_zip', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        basePath: manifest.basePath,
        name: manifest.name,
        files: blockedPaths
      })
    });
    if (!res.ok) throw new Error('Could not build restricted fallback ZIP');
    var blob = await res.blob();
    var a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = (manifest.name || 'folder') + '-restricted-files.zip';
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(function(){ URL.revokeObjectURL(a.href); }, 30000);
  }

  async function runDirectFolderTransfer(manifest){
    if (transferBusy) return;
    var rootHandle;
    try {
      rootHandle = await window.showDirectoryPicker({ mode: 'readwrite' });
    } catch (e) {
      if (e && e.name === 'AbortError') return;
      showChromeOriginSteps(manifest);
      return;
    }

    transferBusy = true;
    saveFolderBtn.disabled = true;
    progWrap.classList.remove('hidden');
    progFill.style.width = '0%';
    progTitle.textContent = 'Creating folder tree...';
    progSpeed.textContent = '';
    progMeta.textContent = manifest.totalFiles + ' files (' + fmtBytes(manifest.totalBytes) + ')';

    var finalizeTick = null;
    try {
      var targetDir = await rootHandle.getDirectoryHandle(manifest.name || 'FileTooFast', { create: true });
      var dirHandles = { '': targetDir };
      var dirPromises = { '': Promise.resolve(targetDir) };

      function ensureDir(relDir){
        if (!relDir || relDir === '.') return dirPromises[''];
        if (dirPromises[relDir]) return dirPromises[relDir];
        var p = (async function(){
          var slashIdx = relDir.lastIndexOf('/');
          var parentRel = slashIdx >= 0 ? relDir.slice(0, slashIdx) : '';
          var leafName = slashIdx >= 0 ? relDir.slice(slashIdx + 1) : relDir;
          var parentH = await ensureDir(parentRel);
          var h = await parentH.getDirectoryHandle(leafName, { create: true });
          dirHandles[relDir] = h;
          return h;
        })();
        dirPromises[relDir] = p;
        return p;
      }

      // 1. Create subfolders level-by-level in parallel (8 concurrent per depth level)
      if (manifest.dirs && manifest.dirs.length > 0) {
        var byDepth = {};
        var maxDepth = 0;
        for (var d = 0; d < manifest.dirs.length; d++) {
          var relD = manifest.dirs[d];
          var depth = relD.split('/').length;
          if (!byDepth[depth]) byDepth[depth] = [];
          byDepth[depth].push(relD);
          if (depth > maxDepth) maxDepth = depth;
        }
        for (var lvl = 1; lvl <= maxDepth; lvl++) {
          var list = byDepth[lvl];
          if (!list || list.length === 0) continue;
          var dCur = 0;
          var dWorkers = [];
          var dConc = Math.min(list.length, 8);
          for (var dw = 0; dw < dConc; dw++) {
            dWorkers.push((async function(){
              while (dCur < list.length) {
                var idx = dCur++;
                await ensureDir(list[idx]);
              }
            })());
          }
          await Promise.all(dWorkers);
        }
      }

      // 2. Sort LARGEST files first so multi-GB files download and finish Chrome's
      //    .crswap flush + Windows Defender close scan IN THE BACKGROUND while smaller files transfer.
      var allFiles = manifest.files.slice().sort(function(a, b){
        return (b.size || 0) - (a.size || 0);
      });

      var WRITE_BATCH_BYTES = 16 * 1024 * 1024; // 16 MiB write batching cuts Chrome IPC calls ~250x
      var SMALL_FILE_THRESHOLD = 4 * 1024 * 1024;
      var MAX_BG_CLOSES = 8;

      var blockedPaths = [];
      var savedCount = 0;
      var completedFiles = 0;
      var totalBytes = allFiles.reduce(function(acc, f){ return acc + (f.size || 0); }, 0);
      var writtenBytes = 0;
      var startTs = performance.now();
      var finalizeStartTs = 0;
      var lastPaintTs = 0;
      var cursor = 0;
      var fatalErr = null;

      // Track true live active downloads and background finalizing files
      var activeDownloads = new Map(); // path -> size
      var closingFiles = new Map();    // path -> size
      var allClosePromises = [];
      var closeSlotWaiters = [];

      function wakeCloseSlotWaiters(){
        while (closeSlotWaiters.length > 0 && closingFiles.size < MAX_BG_CLOSES) {
          closeSlotWaiters.shift()();
        }
      }

      function waitForCloseSlot(){
        if (closingFiles.size < MAX_BG_CLOSES) return Promise.resolve();
        return new Promise(function(resolve){ closeSlotWaiters.push(resolve); });
      }

      function pickDisplayNames(mapObj, limit){
        var arr = [];
        mapObj.forEach(function(sz, name){ arr.push({ name: name, sz: sz }); });
        arr.sort(function(a, b){ return b.sz - a.sz; });
        var out = [];
        for (var i = 0; i < Math.min(limit, arr.length); i++) {
          out.push(arr[i].name + (arr[i].sz >= 10 * 1024 * 1024 ? (' (' + fmtBytes(arr[i].sz) + ')') : ''));
        }
        return out.join(', ');
      }

      function updateUI(force){
        var now = performance.now();
        if (!force && (now - lastPaintTs) < 120) return;
        lastPaintTs = now;
        var elapsed = Math.max(0.1, (now - startTs) / 1000);
        var mbps = (writtenBytes / (1024 * 1024)) / elapsed;
        var rawPct = totalBytes > 0 ? Math.min(100, (writtenBytes / totalBytes) * 100) : 100;
        // Never show misleading 100% while files are still downloading or finalizing on disk
        var pct = (completedFiles < allFiles.length && rawPct >= 99.5) ? 99 : Math.floor(rawPct);

        if (activeDownloads.size === 0 && closingFiles.size > 0 && cursor >= allFiles.length) {
          if (!finalizeStartTs) finalizeStartTs = now;
          var finSec = Math.max(0, Math.floor((now - finalizeStartTs) / 1000));
          progFill.style.width = '99%';
          progTitle.textContent = 'Finalizing on disk: ' + completedFiles + ' / ' + allFiles.length + ' files (' + closingFiles.size + ' saving)';
          progSpeed.textContent = 'Finalizing ' + finSec + 's';
          progMeta.textContent = 'Chrome / Windows Defender finishing: ' + pickDisplayNames(closingFiles, 2);
          return;
        }

        progFill.style.width = pct.toFixed(0) + '%';
        var closeNote = closingFiles.size > 0 ? (' · ' + closingFiles.size + ' finalizing') : '';
        progTitle.textContent = 'Saving directly: ' + completedFiles + ' / ' + allFiles.length + ' files (' + pct + '%)' + closeNote;
        progSpeed.textContent = mbps.toFixed(1) + ' MB/s';
        if (activeDownloads.size > 0) {
          progMeta.textContent = 'Downloading: ' + pickDisplayNames(activeDownloads, 2);
        } else if (closingFiles.size > 0) {
          progMeta.textContent = 'Finalizing: ' + pickDisplayNames(closingFiles, 2);
        }
      }

      // Trigger extra workers (up to 5 total) automatically once cursor reaches small files (<= 4 MiB)
      var resolveSmallReady = null;
      var smallReadyResolved = false;
      var smallReadyPromise = new Promise(function(resolve){ resolveSmallReady = resolve; });
      function checkSmallReady(){
        if (smallReadyResolved) return;
        if (cursor >= allFiles.length || (allFiles[cursor].size || 0) <= SMALL_FILE_THRESHOLD) {
          smallReadyResolved = true;
          if (resolveSmallReady) resolveSmallReady();
        }
      }
      checkSmallReady();

      async function saveOneFile(fileObj){
        if (fatalErr) return;
        var slashIdx = fileObj.path.lastIndexOf('/');
        var parentRel = slashIdx >= 0 ? fileObj.path.slice(0, slashIdx) : '';
        var fileName = slashIdx >= 0 ? fileObj.path.slice(slashIdx + 1) : fileObj.path;
        var parentHandle = dirHandles[parentRel] || await ensureDir(parentRel);

        // Start network fetch and file handle creation in parallel
        var ac = typeof AbortController === 'function' ? new AbortController() : null;
        var fetchPromise = fetch(fileObj.url, { cache: 'no-store', signal: ac ? ac.signal : undefined });
        var writablePromise = parentHandle.getFileHandle(fileName, { create: true })
          .then(function(fh){ return fh.createWritable(); });

        var writable;
        try {
          writable = await writablePromise;
        } catch (err) {
          if (ac) ac.abort();
          fetchPromise.catch(function(){});
          blockedPaths.push(fileObj.path);
          completedFiles++;
          updateUI(true);
          return;
        }

        activeDownloads.set(fileObj.path, fileObj.size || 0);
        updateUI(false);

        try {
          var resp = await fetchPromise;
          if (!resp.ok || !resp.body) throw new Error('HTTP ' + resp.status);
          var reader = resp.body.getReader();
          var chunks = [];
          var buffered = 0;

          while (true) {
            var step = await reader.read();
            if (step.done) break;
            chunks.push(step.value);
            buffered += step.value.byteLength;
            writtenBytes += step.value.byteLength;
            if (buffered >= WRITE_BATCH_BYTES) {
              await writable.write(new Blob(chunks));
              chunks = [];
              buffered = 0;
              updateUI(false);
            } else {
              updateUI(false);
            }
          }
          if (buffered > 0) {
            await writable.write(new Blob(chunks));
            chunks = [];
            buffered = 0;
          }
        } catch (err) {
          activeDownloads.delete(fileObj.path);
          try { await writable.abort(); } catch(e) {}
          throw err;
        }

        activeDownloads.delete(fileObj.path);

        // Hand off writable.close() (Chrome .crswap flush + Windows Defender scan) to the
        // background close pool so this network worker IMMEDIATELY starts the next file!
        await waitForCloseSlot();
        closingFiles.set(fileObj.path, fileObj.size || 0);
        updateUI(true);

        var closeP = (async function(fPath, wStream){
          try {
            await wStream.close();
            savedCount++;
            completedFiles++;
          } catch (err) {
            var eName = err && err.name ? err.name : '';
            if (eName === 'AbortError' || eName === 'NotAllowedError' || eName === 'SecurityError') {
              blockedPaths.push(fPath);
              completedFiles++;
            } else if (!fatalErr) {
              fatalErr = err;
            }
          } finally {
            closingFiles.delete(fPath);
            wakeCloseSlotWaiters();
            updateUI(true);
          }
        })(fileObj.path, writable);

        allClosePromises.push(closeP);
      }

      // Dynamic worker pool:
      // - 3 workers for large files (> 4 MiB) to maximize sequential LAN + SSD throughput
      // - Automatically expands to 5 workers once cursor reaches small files (<= 4 MiB)
      var totalWorkers = Math.min(allFiles.length || 1, 5);
      var workers = [];
      for (var w = 0; w < totalWorkers; w++) {
        workers.push((async function(workerIdx){
          if (workerIdx >= 3) {
            await smallReadyPromise;
          }
          while (cursor < allFiles.length && !fatalErr) {
            var idx = cursor++;
            checkSmallReady();
            await saveOneFile(allFiles[idx]);
          }
        })(w));
      }

      await Promise.all(workers);

      // If any files are still finishing writable.close() on disk, tick the finalizing clock every second
      if (closingFiles.size > 0) {
        updateUI(true);
        finalizeTick = setInterval(function(){ updateUI(true); }, 1000);
      }
      await Promise.all(allClosePromises);
      if (finalizeTick) { clearInterval(finalizeTick); finalizeTick = null; }

      if (fatalErr) throw fatalErr;

      if (blockedPaths.length > 0) {
        await downloadRestrictedBundle(manifest, blockedPaths);
      }

      var elapsedDone = Math.max(0.1, (performance.now() - startTs) / 1000);
      var avgSpeed = (writtenBytes / (1024 * 1024)) / elapsedDone;
      var totalSec = Math.round(elapsedDone);
      var mins = Math.floor(totalSec / 60);
      var secs = totalSec % 60;
      var durLabel = mins > 0 ? (mins + 'm ' + secs + 's') : (secs + 's');
      progFill.style.width = '100%';
      progTitle.textContent = 'Folder saved successfully!';
      progSpeed.textContent = avgSpeed.toFixed(1) + ' MB/s avg · ' + durLabel;
      progMeta.textContent = blockedPaths.length > 0
        ? ('Saved ' + savedCount + ' file(s) straight into "' + manifest.name + '" + downloaded ' + blockedPaths.length + ' browser-blocked file(s) in a small fallback ZIP (or use Raw Folder Sync for 100% raw copy).')
        : ('Saved all ' + savedCount + ' file(s) directly into "' + manifest.name + '" with zero ZIP extraction.');
    } catch (err) {
      if (finalizeTick) { clearInterval(finalizeTick); finalizeTick = null; }
      progTitle.textContent = 'Transfer interrupted';
      progMeta.textContent = String(err && err.message ? err.message : err);
    } finally {
      transferBusy = false;
      saveFolderBtn.disabled = false;
    }
  }

  // Main Handler for "SAVE AS FOLDER" (Direct Folder Save)
  saveFolderBtn.addEventListener('click', async function(){
    if (transferBusy) return;
    hideCond();
    saveFolderBtn.disabled = true;
    var oldLabel = saveFolderBtn.innerHTML;
    saveFolderBtn.textContent = 'SCANNING FOLDER...';

    try {
      var manifest = await scanFolder();
      saveFolderBtn.innerHTML = oldLabel;
      saveFolderBtn.disabled = false;

      if (manifest.totalFiles === 0) {
        condPanel.classList.remove('hidden');
        condPanel.innerHTML = '<div class="cond-title">Empty Folder</div><p class="cond-desc">There are no files inside this folder to transfer.</p>';
        return;
      }

      // IF showDirectoryPicker is available -> launch Direct Folder Save immediately (1 permission prompt, 3 concurrent streams)
      if (typeof window.showDirectoryPicker === 'function') {
        runDirectFolderTransfer(manifest);
      } else {
        // ELSE showDirectoryPicker is locked on plain HTTP (desktop Chrome/Edge) or unsupported (mobile/Safari/Firefox)
        if (isChromiumBrowser()) {
          showChromeOriginSteps(manifest);
        } else {
          showUnsupportedBrowserPanel();
        }
      }
    } catch (err) {
      saveFolderBtn.innerHTML = oldLabel;
      saveFolderBtn.disabled = false;
      condPanel.classList.remove('hidden');
      condPanel.classList.add('warn');
      condPanel.innerHTML = '<div class="cond-title">Scan Failed</div><p class="cond-desc">' + escHtml(String(err)) + '</p>';
    }
  });

  rawSyncBtn.addEventListener('click', function(){
    showRawFolderPanel();
  });
})();
</script></body></html>`

	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write([]byte(htmlOut))
}

func (s *Server) renderPlayerPage(w http.ResponseWriter, filePath string, segs []string) {
	urlPath := buildURLPath(segs, false)
	rawRelPath := buildRawPath(segs)
	streamURL := urlPath + "?stream=1"
	fileName := filepath.Base(filePath)
	encodedPath := url.QueryEscape(rawRelPath)

	htmlOut := `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="color-scheme" content="dark"><title>` + esc(fileName) + ` · FileTooFast Player</title>
<style>
*{box-sizing:border-box}
body{margin:0;min-height:100vh;background:#000;color:#f4f8f5;font-family:system-ui,-apple-system,Segoe UI,sans-serif;padding:20px;display:grid;place-items:center}
main{width:min(100%,980px);background:#0f1110;border:1px solid #272f2a;border-radius:20px;padding:20px}
.head{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-bottom:14px}
a.back{color:#00e676;text-decoration:none;font-weight:800;font-size:13px;letter-spacing:.04em}
.dl-link{color:#b1bcb4;text-decoration:none;font-size:12px;font-weight:700;padding:7px 12px;border-radius:9px;background:#181c19;border:1px solid #272f2a}
.dl-link:hover{border-color:#00e676;color:#00e676}
.title{font-size:17px;font-weight:700;margin:0 0 14px;overflow-wrap:anywhere}

/* Custom Full-Movie Player Shell */
.player-shell{position:relative;width:100%;background:#050605;border-radius:14px;overflow:hidden;border:1px solid #1e2721;user-select:none;-webkit-user-select:none}
.player-shell:fullscreen{border-radius:0;border:0;width:100vw;height:100vh;display:flex;align-items:center;justify-content:center;background:#000}
.player-shell:-webkit-full-screen{border-radius:0;border:0;width:100vw;height:100vh;display:flex;align-items:center;justify-content:center;background:#000}
.player-shell video{display:block;width:100%;max-height:72vh;background:#000;outline:none;cursor:pointer}
.player-shell:fullscreen video,.player-shell:-webkit-full-screen video{max-height:100vh;height:100%;object-fit:contain}
video::cue{background:rgba(0,0,0,.82);color:#fff;font-size:1.08em;text-shadow:0 1px 3px #000}

/* Center Overlay Badge / Spinner */
.center-overlay{position:absolute;inset:0;display:grid;place-items:center;pointer-events:none;transition:opacity .2s}
.center-pill{display:flex;align-items:center;gap:10px;padding:12px 18px;border-radius:999px;background:rgba(10,14,12,.82);border:1px solid rgba(0,230,118,.35);color:#f4f8f5;font-size:13px;font-weight:700;backdrop-filter:blur(6px)}
.spinner{width:18px;height:18px;border:2.5px solid rgba(0,230,118,.25);border-top-color:#00e676;border-radius:50%;animation:spin .75s linear infinite}
@keyframes spin{to{transform:rotate(360deg)}}
.hidden{display:none !important}

/* Bottom Controls Overlay */
.p-controls{position:absolute;left:0;right:0;bottom:0;padding:28px 14px 12px;background:linear-gradient(to top,rgba(0,0,0,.92) 0%,rgba(0,0,0,.62) 65%,rgba(0,0,0,0) 100%);transition:opacity .22s ease;z-index:5}
.player-shell.controls-hidden .p-controls{opacity:0;pointer-events:none}
.player-shell.controls-hidden{cursor:none}

/* Full-Movie Seek Bar */
.seek-wrap{position:relative;height:22px;display:flex;align-items:center;cursor:pointer;touch-action:none;margin-bottom:6px}
.seek-track{position:relative;width:100%;height:5px;border-radius:999px;background:rgba(255,255,255,.22);transition:height .12s}
.seek-wrap:hover .seek-track,.seek-wrap.scrubbing .seek-track{height:7px}
.seek-buf{position:absolute;top:0;bottom:0;left:0%;width:0%;border-radius:999px;background:rgba(255,255,255,.38);pointer-events:none}
.seek-fill{position:absolute;top:0;bottom:0;left:0;width:0%;border-radius:999px;background:#00e676;pointer-events:none}
.seek-thumb{position:absolute;top:50%;left:0%;width:14px;height:14px;border-radius:50%;background:#00e676;border:2px solid #001b0c;transform:translate(-50%,-50%) scale(0.85);transition:transform .12s;pointer-events:none;box-shadow:0 0 8px rgba(0,230,118,.55)}
.seek-wrap:hover .seek-thumb,.seek-wrap.scrubbing .seek-thumb{transform:translate(-50%,-50%) scale(1.15)}
.seek-tip{position:absolute;bottom:24px;left:0;transform:translateX(-50%);padding:4px 8px;border-radius:7px;background:#0b100d;border:1px solid #2b3c31;color:#fff;font-size:11.5px;font-weight:700;font-variant-numeric:tabular-nums;white-space:nowrap;pointer-events:none;opacity:0;transition:opacity .12s}
.seek-wrap:hover .seek-tip,.seek-wrap.scrubbing .seek-tip{opacity:1}

/* Buttons Row */
.p-row{display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:nowrap}
.p-left,.p-right{display:flex;align-items:center;gap:6px;min-width:0}
.p-btn{display:inline-flex;align-items:center;justify-content:center;gap:4px;height:34px;min-width:34px;padding:0 8px;border:0;border-radius:9px;background:rgba(255,255,255,.08);color:#f4f8f5;font-size:12px;font-weight:800;cursor:pointer;transition:background .12s,color .12s}
.p-btn:hover{background:rgba(0,230,118,.22);color:#00e676}
.p-time{font-size:12.5px;font-weight:700;color:#e6efe9;font-variant-numeric:tabular-nums;white-space:nowrap;padding:0 4px}
.p-time span{color:#8fa195;font-weight:600}
.vol-slider{width:70px;accent-color:#00e676;cursor:pointer}
.speed-sel{height:34px;padding:0 8px;border-radius:9px;border:1px solid rgba(255,255,255,.14);background:rgba(15,18,16,.9);color:#f4f8f5;font-size:12px;font-weight:700;cursor:pointer}

.controls{display:grid;grid-template-columns:repeat(auto-fit,minmax(215px,1fr));gap:12px;margin-top:16px}
.box{padding:14px;border-radius:14px;background:#0a0d0b;border:1px solid #243028}
.box label{display:block;font-size:11px;font-weight:800;letter-spacing:.1em;color:#829187;margin-bottom:8px}
.box select,.box input[type=file]{width:100%;padding:10px 12px;border-radius:10px;border:1px solid #344139;background:#080a08;color:#f4f8f5;font-size:13.5px}
.btn{width:100%;padding:10px 12px;border-radius:10px;border:1px solid #00e676;background:#0a301e;color:#00e676;font-size:12px;font-weight:800;letter-spacing:.05em;cursor:pointer}
.btn:hover{background:#10442b}
.sub-sync-row{display:flex;align-items:center;justify-content:space-between;gap:6px;margin-top:8px}
.sub-sync-btn{flex:1;padding:5px 6px;border-radius:7px;border:1px solid #2b3830;background:#141a16;color:#c9d6cd;font-size:11px;font-weight:700;cursor:pointer}
.sub-sync-btn:hover{border-color:#00e676;color:#00e676}
.sub-sync-val{min-width:44px;text-align:center;font-size:11.5px;font-weight:700;color:#00e676;font-variant-numeric:tabular-nums}
.status{margin-top:12px;font-size:12.5px;color:#9eb0a4;line-height:1.45}
@media(max-width:600px){
  body{padding:10px}
  main{padding:14px}
  .vol-slider{display:none}
  .p-time{font-size:11.5px}
}
</style></head><body><main>
<div class="head"><a class="back" href="javascript:history.back()">← BACK TO FILES</a><a class="dl-link" href="` + esc(urlPath) + `">DOWNLOAD ORIGINAL</a></div>
<div class="title">` + esc(fileName) + `</div>

<div id="playerShell" class="player-shell">
  <video id="v" playsinline preload="metadata" crossorigin="anonymous"></video>
  <div id="centerOverlay" class="center-overlay hidden">
    <div class="center-pill"><span class="spinner"></span><span id="overlayText">Seeking...</span></div>
  </div>
  <div id="pControls" class="p-controls">
    <div id="seekWrap" class="seek-wrap">
      <div id="seekTip" class="seek-tip">00:00</div>
      <div class="seek-track">
        <div id="seekBuf" class="seek-buf"></div>
        <div id="seekFill" class="seek-fill"></div>
        <div id="seekThumb" class="seek-thumb"></div>
      </div>
    </div>
    <div class="p-row">
      <div class="p-left">
        <button id="playBtn" class="p-btn" type="button" title="Play / Pause (Space)">▶</button>
        <button id="rwBtn" class="p-btn" type="button" title="Back 10s (Left Arrow)">-10s</button>
        <button id="fwBtn" class="p-btn" type="button" title="Forward 10s (Right Arrow)">+10s</button>
        <div class="p-time"><b id="curTime">00:00</b> <span>/</span> <span id="totTime">00:00</span></div>
      </div>
      <div class="p-right">
        <button id="muteBtn" class="p-btn" type="button" title="Mute (M)">🔊</button>
        <input id="volSlider" class="vol-slider" type="range" min="0" max="1" step="0.05" value="1" title="Volume">
        <select id="speedSel" class="speed-sel" title="Playback Speed">
          <option value="0.75">0.75x</option>
          <option value="1" selected>1x</option>
          <option value="1.25">1.25x</option>
          <option value="1.5">1.5x</option>
          <option value="2">2x</option>
        </select>
        <button id="fsBtn" class="p-btn" type="button" title="Fullscreen (F)">⛶</button>
      </div>
    </div>
  </div>
</div>

<div class="controls">
  <div class="box"><label for="audioSel">AUDIO TRACK</label><select id="audioSel"><option value="0">Loading tracks...</option></select></div>
  <div class="box"><label for="subSel">SUBTITLES</label><select id="subSel"><option value="off">Off</option></select><div class="sub-sync-row"><button id="subMinusBtn" class="sub-sync-btn" type="button">-0.5s</button><span id="subDelayVal" class="sub-sync-val" title="Click to reset">0.0s</span><button id="subPlusBtn" class="sub-sync-btn" type="button">+0.5s</button></div></div>
  <div class="box"><label for="localSub">LOAD EXTERNAL SUBTITLE (.SRT / .VTT / .ASS)</label><input id="localSub" type="file" accept=".srt,.vtt,.ass,.ssa"></div>
  <div class="box"><label>COMPATIBILITY MODE</label><button id="compatBtn" class="btn" type="button">FORCE VIDEO TRANSCODE (IF BLACK SCREEN, SUBTITLE OR AUDIO OUT OF SYNC)</button></div>
</div>
<div id="status" class="status">Inspecting video, audio, and subtitle tracks on your PC...</div>
</main>
<script src="/assets/hls.min.js"></script>
<script>
(function(){
  var mediaPath = "` + encodedPath + `";
  var directUrl = "` + esc(streamURL) + `";

  var playerShell = document.getElementById('playerShell');
  var video = document.getElementById('v');
  var centerOverlay = document.getElementById('centerOverlay');
  var overlayText = document.getElementById('overlayText');
  var pControls = document.getElementById('pControls');
  var seekWrap = document.getElementById('seekWrap');
  var seekTip = document.getElementById('seekTip');
  var seekBuf = document.getElementById('seekBuf');
  var seekFill = document.getElementById('seekFill');
  var seekThumb = document.getElementById('seekThumb');
  var playBtn = document.getElementById('playBtn');
  var rwBtn = document.getElementById('rwBtn');
  var fwBtn = document.getElementById('fwBtn');
  var curTimeEl = document.getElementById('curTime');
  var totTimeEl = document.getElementById('totTime');
  var muteBtn = document.getElementById('muteBtn');
  var volSlider = document.getElementById('volSlider');
  var speedSel = document.getElementById('speedSel');
  var fsBtn = document.getElementById('fsBtn');

  var audioSel = document.getElementById('audioSel');
  var subSel = document.getElementById('subSel');
  var subMinusBtn = document.getElementById('subMinusBtn');
  var subPlusBtn = document.getElementById('subPlusBtn');
  var subDelayVal = document.getElementById('subDelayVal');
  var localSub = document.getElementById('localSub');
  var compatBtn = document.getElementById('compatBtn');
  var statusEl = document.getElementById('status');

  var hls = null;
  var isHlsMode = false;
  var currentSessionId = '';
  var forceTranscode = false;
  var activeBurnSub = -1;
  var probeData = null;
  var totalDuration = 0;

  var activeSubEl = null;
  var activeSubBlobUrl = null;
  var localSubRawVtt = '';
  var localSubName = '';
  var vttCache = {};

  var baseOffsetSec = 0;
  var pendingSeekSec = null;
  var seekDebounceTimer = null;
  var isScrubbing = false;
  var scrubPreviewSec = 0;
  var hideControlsTimer = null;

  var netRetryCount = 0;
  var mediaRetryCount = 0;
  var startGen = 0;
  var subGen = 0;
  var blackScreenTimer = null;
  var freezeWatchdogTimer = null;
  var subDelaySec = 0;

  function setStatus(t){ statusEl.textContent = t; }

  function showOverlay(msg){
    if (msg) {
      overlayText.textContent = msg;
      centerOverlay.classList.remove('hidden');
    } else {
      centerOverlay.classList.add('hidden');
    }
  }

  function fmtClock(sec){
    if (!isFinite(sec) || sec < 0) sec = 0;
    var s = Math.floor(sec);
    var h = Math.floor(s / 3600);
    var m = Math.floor((s % 3600) / 60);
    var r = s % 60;
    var mm = (m < 10 ? '0' : '') + m;
    var rr = (r < 10 ? '0' : '') + r;
    return h > 0 ? (h + ':' + mm + ':' + rr) : (mm + ':' + rr);
  }

  function getTotalDuration(){
    if (probeData && probeData.duration > 0) return probeData.duration;
    if (isFinite(video.duration) && video.duration > 0) {
      return isHlsMode ? (baseOffsetSec + video.duration) : video.duration;
    }
    return totalDuration || 0;
  }

  function getAbsTime(){
    if (pendingSeekSec !== null) return pendingSeekSec;
    var t = isHlsMode ? (baseOffsetSec + Number(video.currentTime || 0)) : Number(video.currentTime || 0);
    var dur = getTotalDuration();
    if (dur > 0 && t > dur) t = dur;
    return Math.max(0, t);
  }

  function getHlsMaxAvailableLocal(){
    var maxEnd = 0;
    try {
      if (video.seekable && video.seekable.length > 0) {
        maxEnd = Math.max(maxEnd, video.seekable.end(video.seekable.length - 1));
      }
      if (video.buffered && video.buffered.length > 0) {
        maxEnd = Math.max(maxEnd, video.buffered.end(video.buffered.length - 1));
      }
      if (isFinite(video.duration) && video.duration > 0) {
        maxEnd = Math.max(maxEnd, video.duration);
      }
    } catch(e){}
    return maxEnd;
  }

  function updateTimelineUI(){
    var dur = getTotalDuration();
    if (dur > 0) totalDuration = dur;
    var cur = isScrubbing ? scrubPreviewSec : getAbsTime();
    curTimeEl.textContent = fmtClock(cur);
    totTimeEl.textContent = fmtClock(dur);

    var pct = dur > 0 ? Math.max(0, Math.min(100, (cur / dur) * 100)) : 0;
    seekFill.style.width = pct.toFixed(3) + '%';
    seekThumb.style.left = pct.toFixed(3) + '%';

    if (dur > 0 && video.buffered && video.buffered.length > 0) {
      var bufStartAbs = isHlsMode ? baseOffsetSec : 0;
      var bufEndLocal = video.buffered.end(video.buffered.length - 1);
      var bufEndAbs = Math.min(dur, bufStartAbs + bufEndLocal);
      var leftPct = Math.max(0, Math.min(100, (bufStartAbs / dur) * 100));
      var rightPct = Math.max(leftPct, Math.min(100, (bufEndAbs / dur) * 100));
      seekBuf.style.left = leftPct.toFixed(3) + '%';
      seekBuf.style.width = (rightPct - leftPct).toFixed(3) + '%';
    } else {
      seekBuf.style.left = '0%';
      seekBuf.style.width = '0%';
    }

    playBtn.textContent = video.paused ? '▶' : '⏸';
    muteBtn.textContent = (video.muted || video.volume === 0) ? '🔇' : '🔊';
  }

  function revealControls(){
    playerShell.classList.remove('controls-hidden');
    if (hideControlsTimer) clearTimeout(hideControlsTimer);
    if (!video.paused && !isScrubbing) {
      hideControlsTimer = setTimeout(function(){
        if (!video.paused && !isScrubbing) {
          playerShell.classList.add('controls-hidden');
        }
      }, 3000);
    }
  }

  function seekToAbsolute(targetSec){
    var dur = getTotalDuration();
    if (dur > 0) {
      targetSec = Math.max(0, Math.min(Math.max(0, dur - 0.5), targetSec));
    } else {
      targetSec = Math.max(0, targetSec);
    }

    if (!isHlsMode) {
      pendingSeekSec = null;
      video.currentTime = targetSec;
      updateTimelineUI();
      revealControls();
      return;
    }

    // Inside current HLS session window -> instant seek without restarting FFmpeg!
    var localTarget = targetSec - baseOffsetSec;
    var maxLocal = getHlsMaxAvailableLocal();
    if (pendingSeekSec === null && localTarget >= 0 && maxLocal > 0 && localTarget <= maxLocal - 0.5) {
      video.currentTime = localTarget;
      updateTimelineUI();
      revealControls();
      return;
    }

    // Outside current window (seeking backward before audio/sub switch OR jumping ahead of remuxed edge)
    pendingSeekSec = targetSec;
    updateTimelineUI();
    showOverlay('Seeking to ' + fmtClock(targetSec) + '...');
    revealControls();

    if (seekDebounceTimer) clearTimeout(seekDebounceTimer);
    seekDebounceTimer = setTimeout(function(){
      seekDebounceTimer = null;
      var goTo = pendingSeekSec;
      if (goTo === null) return;
      startHLS(Number(audioSel.value || 0), goTo, forceTranscode, activeBurnSub);
    }, 260);
  }

  function calcSeekFromClientX(clientX){
    var rect = seekWrap.getBoundingClientRect();
    var ratio = rect.width > 0 ? Math.max(0, Math.min(1, (clientX - rect.left) / rect.width)) : 0;
    var dur = getTotalDuration();
    return { ratio: ratio, sec: ratio * dur };
  }

  seekWrap.addEventListener('pointerdown', function(ev){
    ev.preventDefault();
    seekWrap.setPointerCapture(ev.pointerId);
    isScrubbing = true;
    seekWrap.classList.add('scrubbing');
    var info = calcSeekFromClientX(ev.clientX);
    scrubPreviewSec = info.sec;
    seekTip.style.left = (info.ratio * 100).toFixed(2) + '%';
    seekTip.textContent = fmtClock(info.sec);
    updateTimelineUI();
  });

  seekWrap.addEventListener('pointermove', function(ev){
    var info = calcSeekFromClientX(ev.clientX);
    seekTip.style.left = (info.ratio * 100).toFixed(2) + '%';
    seekTip.textContent = fmtClock(info.sec);
    if (isScrubbing) {
      scrubPreviewSec = info.sec;
      updateTimelineUI();
    }
  });

  function finishScrub(ev){
    if (!isScrubbing) return;
    isScrubbing = false;
    seekWrap.classList.remove('scrubbing');
    var info = calcSeekFromClientX(ev.clientX);
    seekToAbsolute(info.sec);
  }
  seekWrap.addEventListener('pointerup', finishScrub);
  seekWrap.addEventListener('pointercancel', finishScrub);

  function togglePlay(){
    if (video.paused) {
      video.play().catch(function(){});
    } else {
      video.pause();
    }
    revealControls();
  }

  function toggleFullscreen(){
    if (document.fullscreenElement || document.webkitFullscreenElement) {
      if (document.exitFullscreen) document.exitFullscreen();
      else if (document.webkitExitFullscreen) document.webkitExitFullscreen();
      return;
    }
    if (playerShell.requestFullscreen) {
      playerShell.requestFullscreen().catch(function(){
        if (video.webkitEnterFullscreen) video.webkitEnterFullscreen();
      });
    } else if (playerShell.webkitRequestFullscreen) {
      playerShell.webkitRequestFullscreen();
    } else if (video.webkitEnterFullscreen) {
      video.webkitEnterFullscreen();
    }
  }

  playBtn.addEventListener('click', togglePlay);
  video.addEventListener('click', togglePlay);
  video.addEventListener('dblclick', toggleFullscreen);
  rwBtn.addEventListener('click', function(){ seekToAbsolute(getAbsTime() - 10); });
  fwBtn.addEventListener('click', function(){ seekToAbsolute(getAbsTime() + 10); });
  muteBtn.addEventListener('click', function(){
    video.muted = !video.muted;
    updateTimelineUI();
  });
  volSlider.addEventListener('input', function(){
    video.volume = Number(volSlider.value);
    video.muted = video.volume === 0;
    updateTimelineUI();
  });
  speedSel.addEventListener('change', function(){
    video.playbackRate = Number(speedSel.value || 1);
  });
  fsBtn.addEventListener('click', toggleFullscreen);

  playerShell.addEventListener('mousemove', revealControls);
  playerShell.addEventListener('touchstart', revealControls, { passive: true });

  video.addEventListener('timeupdate', updateTimelineUI);
  video.addEventListener('progress', updateTimelineUI);
  video.addEventListener('loadedmetadata', updateTimelineUI);
  video.addEventListener('play', function(){ updateTimelineUI(); revealControls(); });
  video.addEventListener('pause', function(){ updateTimelineUI(); playerShell.classList.remove('controls-hidden'); });
  video.addEventListener('waiting', function(){ if (pendingSeekSec === null) showOverlay('Buffering...'); });
  video.addEventListener('playing', function(){ showOverlay(''); updateTimelineUI(); });
  video.addEventListener('canplay', function(){ if (pendingSeekSec === null) showOverlay(''); });

  document.addEventListener('keydown', function(ev){
    var tag = (ev.target && ev.target.tagName) ? ev.target.tagName.toLowerCase() : '';
    if (tag === 'input' || tag === 'select' || tag === 'textarea') return;
    if (ev.code === 'Space' || ev.key === 'k' || ev.key === 'K') {
      ev.preventDefault(); togglePlay();
    } else if (ev.key === 'ArrowLeft' || ev.key === 'j' || ev.key === 'J') {
      ev.preventDefault(); seekToAbsolute(getAbsTime() - 10);
    } else if (ev.key === 'ArrowRight' || ev.key === 'l' || ev.key === 'L') {
      ev.preventDefault(); seekToAbsolute(getAbsTime() + 10);
    } else if (ev.key === 'f' || ev.key === 'F') {
      ev.preventDefault(); toggleFullscreen();
    } else if (ev.key === 'm' || ev.key === 'M') {
      ev.preventDefault(); video.muted = !video.muted; updateTimelineUI();
    } else if (ev.key === 'ArrowUp') {
      ev.preventDefault(); video.volume = Math.min(1, video.volume + 0.1); volSlider.value = video.volume; video.muted = false; updateTimelineUI();
    } else if (ev.key === 'ArrowDown') {
      ev.preventDefault(); video.volume = Math.max(0, video.volume - 0.1); volSlider.value = video.volume; updateTimelineUI();
    }
  });

  function ensureHlsLib(){
    if (window.Hls) return Promise.resolve(true);
    return new Promise(function(resolve){
      var s = document.createElement('script');
      s.src = 'https://cdn.jsdelivr.net/npm/hls.js@1.5.18/dist/hls.min.js';
      s.onload = function(){ resolve(!!window.Hls); };
      s.onerror = function(){ resolve(false); };
      document.head.appendChild(s);
    });
  }

  function browserSupportsHevc(){
    if (window.MediaSource && typeof MediaSource.isTypeSupported === 'function') {
      if (MediaSource.isTypeSupported('video/mp4; codecs="hvc1.1.6.L120.90"') ||
          MediaSource.isTypeSupported('video/mp4; codecs="hev1.1.6.L120.90"')) {
        return true;
      }
      return false;
    }
    return !!(video.canPlayType && video.canPlayType('video/mp4; codecs="hvc1.1.6.L93.B0"'));
  }

  function stopHlsSession(){
    if (blackScreenTimer) { clearTimeout(blackScreenTimer); blackScreenTimer = null; }
    if (freezeWatchdogTimer) { clearInterval(freezeWatchdogTimer); freezeWatchdogTimer = null; }
    if (hls) { hls.destroy(); hls = null; }
    if (currentSessionId) {
      navigator.sendBeacon('/api/media/hls/stop?id=' + encodeURIComponent(currentSessionId));
      currentSessionId = '';
    }
  }
  window.addEventListener('beforeunload', stopHlsSession);

  function parseVttTime(str){
    var p = str.trim().replace(',', '.').split(':');
    if (p.length === 3) return Number(p[0])*3600 + Number(p[1])*60 + Number(p[2]);
    if (p.length === 2) return Number(p[0])*60 + Number(p[1]);
    return 0;
  }

  function fmtVttTime(sec){
    if (sec < 0) sec = 0;
    var h = Math.floor(sec / 3600);
    var m = Math.floor((sec % 3600) / 60);
    var s = sec % 60;
    var hh = (h < 10 ? '0' : '') + h;
    var mm = (m < 10 ? '0' : '') + m;
    var ss = (s < 10 ? '0' : '') + s.toFixed(3);
    return hh + ':' + mm + ':' + ss;
  }

  function shiftVtt(vttText, offsetSec){
    if (!offsetSec || Math.abs(offsetSec) < 0.02) return vttText;
    var lines = vttText.replace(/\r\n?/g, '\n').split('\n');
    var out = ['WEBVTT', ''];
    var i = 0;
    while (i < lines.length && lines[i].trim() !== '') i++;
    var cueRe = /^(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{3})\s+-->\s+(\d{1,2}:\d{2}(?::\d{2})?[.,]\d{3})(.*)$/;
    while (i < lines.length) {
      var line = lines[i];
      var m = line.match(cueRe);
      if (m) {
        var st = parseVttTime(m[1]) - offsetSec;
        var en = parseVttTime(m[2]) - offsetSec;
        var rest = m[3] || '';
        i++;
        var body = [];
        while (i < lines.length && lines[i].trim() !== '') {
          body.push(lines[i]);
          i++;
        }
        if (en > 0 && body.length > 0) {
          out.push(fmtVttTime(Math.max(0, st)) + ' --> ' + fmtVttTime(en) + rest);
          for (var j = 0; j < body.length; j++) out.push(body[j]);
          out.push('');
        }
      } else {
        i++;
      }
    }
    return out.join('\n');
  }

  function clearTextSubtitles(){
    if (activeSubEl) {
      try { activeSubEl.track.mode = 'disabled'; } catch(e){}
      activeSubEl.remove();
      activeSubEl = null;
    }
    if (activeSubBlobUrl) {
      URL.revokeObjectURL(activeSubBlobUrl);
      activeSubBlobUrl = null;
    }
    if (video.textTracks) {
      for (var i = 0; i < video.textTracks.length; i++) {
        video.textTracks[i].mode = 'disabled';
      }
    }
  }

  function mountVttText(rawVtt, label){
    clearTextSubtitles();
    var effectiveShift = (isHlsMode ? baseOffsetSec : 0) - subDelaySec;
    var shifted = shiftVtt(rawVtt, effectiveShift);
    activeSubBlobUrl = URL.createObjectURL(new Blob([shifted], { type: 'text/vtt;charset=utf-8' }));
    var tr = document.createElement('track');
    tr.kind = 'subtitles';
    tr.label = label || 'Subtitles';
    tr.srclang = 'en';
    tr.src = activeSubBlobUrl;
    tr.default = true;
    video.appendChild(tr);
    activeSubEl = tr;

    var forceShow = function(){
      if (activeSubEl !== tr) return;
      if (video.textTracks) {
        for (var i = 0; i < video.textTracks.length; i++) {
          video.textTracks[i].mode = (video.textTracks[i] === tr.track) ? 'showing' : 'disabled';
        }
      }
      if (tr.track) tr.track.mode = 'showing';
    };
    forceShow();
    tr.addEventListener('load', function(){
      forceShow();
      setStatus('Subtitles active (' + (label || 'WebVTT') + ').');
    });
    setTimeout(forceShow, 200);
  }

  async function applyTextSubtitle(val){
    var mySubGen = ++subGen;
    clearTextSubtitles();
    if (val === 'off' || val.indexOf('img:') === 0) return;

    if (val === 'local') {
      if (localSubRawVtt) {
        mountVttText(localSubRawVtt, localSubName || 'Local Subtitle');
      }
      return;
    }

    var src = '';
    var label = 'Subtitles';
    if (val.indexOf('emb:') === 0) {
      src = '/api/media/sub?path=' + mediaPath + '&stream=' + encodeURIComponent(val.slice(4));
      label = 'Embedded';
      setStatus('Extracting embedded subtitle track (first load caches it on PC)...');
    } else if (val.indexOf('ext:') === 0) {
      src = '/api/media/extsub?path=' + encodeURIComponent(val.slice(4));
      label = 'External';
      setStatus('Loading external subtitle from PC...');
    }
    if (!src) return;

    try {
      var vttText = vttCache[src];
      if (!vttText) {
        var r = await fetch(src, { cache: 'no-store' });
        if (!r.ok) {
          var errMsg = await r.text();
          throw new Error(errMsg || ('HTTP ' + r.status));
        }
        vttText = await r.text();
        vttCache[src] = vttText;
      }
      if (mySubGen !== subGen) return;
      mountVttText(vttText, label);
    } catch (err) {
      if (mySubGen !== subGen) return;
      setStatus('Subtitle error: ' + String(err && err.message ? err.message : err));
    }
  }

  function scheduleBlackScreenCheck(myGen){
    if (blackScreenTimer) { clearTimeout(blackScreenTimer); blackScreenTimer = null; }
    if (freezeWatchdogTimer) { clearInterval(freezeWatchdogTimer); freezeWatchdogTimer = null; }
    if (!probeData || !probeData.videoCodec) return;

    // 1. Startup black-screen check (audio playing, videoWidth === 0)
    if (!forceTranscode && activeBurnSub < 0) {
      blackScreenTimer = setTimeout(function(){
        if (myGen !== startGen || forceTranscode) return;
        if (!video.paused && video.readyState >= 2 && video.videoWidth === 0) {
          forceTranscode = true;
          var resumeAt = getAbsTime();
          setStatus('Audio playing without video (' + probeData.videoCodec.toUpperCase() + ' not decoded by browser) — auto-switching to compatible H.264 transcode...');
          startHLS(Number(audioSel.value || 0), resumeAt, true, activeBurnSub);
        }
      }, 2500);
    }

    // 2. Continuous video-freeze watchdog: detects when audio keeps playing while video frame is stuck
    var lastTime = -1;
    var lastFrames = -1;
    var frozenStrikes = 0;
    var recoveryTries = 0;
    freezeWatchdogTimer = setInterval(function(){
      if (myGen !== startGen) {
        clearInterval(freezeWatchdogTimer);
        freezeWatchdogTimer = null;
        return;
      }
      if (video.paused || video.ended || video.readyState < 3 || pendingSeekSec !== null) {
        lastTime = -1;
        lastFrames = -1;
        frozenStrikes = 0;
        return;
      }
      var q = (typeof video.getVideoPlaybackQuality === 'function') ? video.getVideoPlaybackQuality() : null;
      if (!q || typeof q.totalVideoFrames !== 'number') return;
      var curT = Number(video.currentTime || 0);
      var curF = q.totalVideoFrames;
      if (lastTime >= 0 && (curT - lastTime) >= 1.2 && curF === lastFrames) {
        frozenStrikes++;
        if (frozenStrikes >= 2) {
          frozenStrikes = 0;
          recoveryTries++;
          if (recoveryTries === 1 && hls) {
            setStatus('Video frame stalled — nudging decoder...');
            try { video.currentTime = curT + 0.25; } catch(e){}
          } else if (!forceTranscode) {
            forceTranscode = true;
            var resumeAtF = getAbsTime();
            setStatus('Video froze during copy remux — auto-switching to compatible H.264 stream at ' + fmtClock(resumeAtF) + '...');
            startHLS(Number(audioSel.value || 0), resumeAtF, true, activeBurnSub);
          } else if (hls) {
            setStatus('Recovering video decoder...');
            hls.recoverMediaError();
          }
        }
      } else {
        frozenStrikes = 0;
        if (curF > lastFrames) recoveryTries = 0;
      }
      lastTime = curT;
      lastFrames = curF;
    }, 1500);
  }

  async function startHLS(audioIdx, seekSec, transcode, burnSub){
    var myGen = ++startGen;
    isHlsMode = true;
    netRetryCount = 0;
    mediaRetryCount = 0;
    if (blackScreenTimer) { clearTimeout(blackScreenTimer); blackScreenTimer = null; }
    if (freezeWatchdogTimer) { clearInterval(freezeWatchdogTimer); freezeWatchdogTimer = null; }
    baseOffsetSec = Math.max(0, Number(seekSec || 0));
    pendingSeekSec = baseOffsetSec;
    if (typeof burnSub === 'number') activeBurnSub = burnSub;

    audioSel.disabled = true;
    subSel.disabled = true;
    updateTimelineUI();

    var modeMsg = activeBurnSub >= 0
      ? ('Burning image subtitles at ' + fmtClock(baseOffsetSec) + '...')
      : (transcode ? ('Transcoding video at ' + fmtClock(baseOffsetSec) + '...') : ('Loading stream at ' + fmtClock(baseOffsetSec) + '...'));
    setStatus(modeMsg);
    showOverlay(modeMsg);

    var prev = currentSessionId;
    if (hls) { hls.destroy(); hls = null; }

    var url = '/api/media/hls/start?path=' + mediaPath +
      '&audio=' + audioIdx +
      '&start=' + baseOffsetSec.toFixed(2) +
      (transcode ? '&transcode=1' : '') +
      (activeBurnSub >= 0 ? '&sub=' + activeBurnSub : '') +
      (prev ? '&prev=' + encodeURIComponent(prev) : '');

    var res;
    try {
      res = await fetch(url);
    } catch (e) {
      if (myGen !== startGen) return;
      pendingSeekSec = null;
      showOverlay('');
      audioSel.disabled = false;
      subSel.disabled = false;
      setStatus('Network error starting stream. Check your Wi-Fi connection.');
      return;
    }

    if (!res.ok) {
      if (myGen !== startGen) return;
      var errTxt = await res.text();
      audioSel.disabled = false;
      subSel.disabled = false;
      if (!transcode && activeBurnSub < 0) {
        forceTranscode = true;
        setStatus('Copy remux failed — switching automatically to compatible H.264 transcode...');
        startHLS(audioIdx, baseOffsetSec, true, -1);
        return;
      }
      pendingSeekSec = null;
      showOverlay('');
      isHlsMode = false;
      setStatus('HLS error: ' + errTxt + ' — falling back to direct stream.');
      video.src = directUrl;
      return;
    }

    var data = await res.json();
    if (myGen !== startGen) {
      // A newer seek/switch superseded this request — stop the orphaned FFmpeg worker immediately
      if (data && data.sessionId) {
        navigator.sendBeacon('/api/media/hls/stop?id=' + encodeURIComponent(data.sessionId));
      }
      return;
    }
    currentSessionId = data.sessionId;
    var playlistUrl = data.playlistUrl;
    if (typeof data.actualStart === 'number' && isFinite(data.actualStart) && data.actualStart >= 0) {
      baseOffsetSec = data.actualStart;
      pendingSeekSec = data.actualStart;
      updateTimelineUI();
    }

    await ensureHlsLib();
    if (myGen !== startGen) return;

    var reattachTextSub = function(){
      if (activeBurnSub < 0 && subSel.value && subSel.value !== 'off' && subSel.value.indexOf('img:') !== 0) {
        applyTextSubtitle(subSel.value);
      }
    };

    if (window.Hls && Hls.isSupported()) {
      hls = new Hls({
        startPosition: 0,
        maxBufferLength: 30,
        maxMaxBufferLength: 60,
        backBufferLength: 30,
        maxBufferHole: 1.0,
        nudgeOffset: 0.2,
        nudgeMaxRetry: 8,
        enableWorker: true,
        fragLoadingTimeOut: 25000,
        fragLoadingMaxRetry: 8,
        fragLoadingRetryDelay: 700,
        manifestLoadingTimeOut: 20000,
        manifestLoadingMaxRetry: 6,
        levelLoadingTimeOut: 20000,
        levelLoadingMaxRetry: 6
      });
      hls.loadSource(playlistUrl);
      hls.attachMedia(video);
      hls.on(Hls.Events.MANIFEST_PARSED, function(){
        if (myGen !== startGen) return;
        pendingSeekSec = null;
        audioSel.disabled = false;
        subSel.disabled = false;
        video.playbackRate = Number(speedSel.value || 1);
        var label = activeBurnSub >= 0
          ? 'Streaming via HLS with burned-in image subtitles (full timeline seek active).'
          : ('Streaming via HLS (' + (transcode ? 'compatible H.264 transcode' : 'original video copy') + ' · full timeline seek active).');
        setStatus(label);
        showOverlay('');
        updateTimelineUI();
        video.play().catch(function(){});
        reattachTextSub();
        scheduleBlackScreenCheck(myGen);
      });
      hls.on(Hls.Events.FRAG_LOADED, function(){
        netRetryCount = 0;
        updateTimelineUI();
      });
      hls.on(Hls.Events.ERROR, function(ev, d){
        if (!d || !d.fatal || myGen !== startGen) return;
        if (d.type === Hls.ErrorTypes.NETWORK_ERROR) {
          netRetryCount++;
          if (netRetryCount <= 5) {
            setStatus('Stream hiccup (' + d.details + ') — reconnecting (' + netRetryCount + '/5)...');
            setTimeout(function(){
              if (hls && myGen === startGen) hls.startLoad();
            }, 600 * netRetryCount);
            return;
          }
          var resumeAt = getAbsTime();
          setStatus('Restarting stream at ' + fmtClock(resumeAt) + ' after ' + d.details + '...');
          startHLS(Number(audioSel.value || 0), resumeAt, forceTranscode, activeBurnSub);
          return;
        }
        if (d.type === Hls.ErrorTypes.MEDIA_ERROR) {
          mediaRetryCount++;
          if (mediaRetryCount <= 2) {
            setStatus('Recovering media buffer (' + d.details + ')...');
            hls.recoverMediaError();
            return;
          }
          if (!forceTranscode) {
            forceTranscode = true;
            var resumeAtM = getAbsTime();
            setStatus('Browser could not decode original video codec — switching to compatible H.264 transcode...');
            startHLS(Number(audioSel.value || 0), resumeAtM, true, activeBurnSub);
            return;
          }
        }
        pendingSeekSec = null;
        showOverlay('');
        audioSel.disabled = false;
        subSel.disabled = false;
        setStatus('Playback error: ' + d.details);
      });
    } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
      pendingSeekSec = null;
      showOverlay('');
      audioSel.disabled = false;
      subSel.disabled = false;
      video.src = playlistUrl;
      video.playbackRate = Number(speedSel.value || 1);
      video.play().catch(function(){});
      setStatus('Streaming via native Safari HLS (full timeline seek active).');
      updateTimelineUI();
      reattachTextSub();
    } else {
      pendingSeekSec = null;
      showOverlay('');
      isHlsMode = false;
      audioSel.disabled = false;
      subSel.disabled = false;
      video.src = directUrl;
      setStatus('Direct playback fallback.');
    }
  }

  audioSel.addEventListener('change', function(){
    var idx = Number(audioSel.value || 0);
    var t = getAbsTime();
    startHLS(idx, t, forceTranscode, activeBurnSub);
  });

  function updateSubDelay(delta, reset){
    subDelaySec = reset ? 0 : Math.round((subDelaySec + delta) * 10) / 10;
    subDelayVal.textContent = (subDelaySec > 0 ? '+' : '') + subDelaySec.toFixed(1) + 's';
    if (activeBurnSub < 0 && subSel.value && subSel.value !== 'off' && subSel.value.indexOf('img:') !== 0) {
      applyTextSubtitle(subSel.value);
    }
  }
  subMinusBtn.addEventListener('click', function(){ updateSubDelay(-0.5, false); });
  subPlusBtn.addEventListener('click', function(){ updateSubDelay(0.5, false); });
  subDelayVal.addEventListener('click', function(){ updateSubDelay(0, true); });

  subSel.addEventListener('change', function(){
    var val = subSel.value;
    var t = getAbsTime();
    if (val.indexOf('img:') === 0) {
      clearTextSubtitles();
      var streamIdx = Number(val.slice(4));
      startHLS(Number(audioSel.value || 0), t, true, streamIdx);
      return;
    }
    if (activeBurnSub >= 0) {
      activeBurnSub = -1;
      startHLS(Number(audioSel.value || 0), t, forceTranscode, -1);
      return;
    }
    applyTextSubtitle(val);
    if (val === 'off') setStatus('Subtitles turned off.');
  });

  compatBtn.addEventListener('click', function(){
    forceTranscode = true;
    var idx = Number(audioSel.value || 0);
    var t = getAbsTime();
    startHLS(idx, t, true, activeBurnSub);
  });

  localSub.addEventListener('change', function(){
    var f = localSub.files && localSub.files[0];
    if (!f) return;
    var reader = new FileReader();
    reader.onload = function(){
      var txt = String(reader.result || '').replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n');
      var lower = f.name.toLowerCase();
      if (lower.endsWith('.srt')) {
        txt = 'WEBVTT\n\n' + txt.replace(/(^|\n)(\s*\d{2}:\d{2}:\d{2}),(\d{3})(\s+-->\s+)(\d{2}:\d{2}:\d{2}),(\d{3})/g, '$1$2.$3$4$5.$6');
      } else if (lower.endsWith('.ass') || lower.endsWith('.ssa')) {
        var lines = txt.split('\n'), out = ['WEBVTT', ''];
        for (var i = 0; i < lines.length; i++) {
          if (lines[i].indexOf('Dialogue:') === 0) {
            var parts = lines[i].slice(9).split(',');
            if (parts.length >= 10) {
              var sT = parts[1].trim().replace(/\.(\d{2})$/, '.$10');
              var eT = parts[2].trim().replace(/\.(\d{2})$/, '.$10');
              if (sT.length === 10) sT = '0' + sT;
              if (eT.length === 10) eT = '0' + eT;
              var body = parts.slice(9).join(',').replace(/\\N|\\n/g, '\n').replace(/\{[^}]*\}/g, '').trim();
              if (body) out.push(sT + ' --> ' + eT + '\n' + body + '\n');
            }
          }
        }
        txt = out.join('\n');
      } else if (txt.trim().indexOf('WEBVTT') !== 0) {
        txt = 'WEBVTT\n\n' + txt;
      }
      localSubRawVtt = txt;
      localSubName = f.name;

      var prevOpt = subSel.querySelector('option[value="local"]');
      if (prevOpt) prevOpt.remove();
      var opt = document.createElement('option');
      opt.value = 'local';
      opt.textContent = 'Local file: ' + f.name;
      subSel.appendChild(opt);
      subSel.value = 'local';

      if (activeBurnSub >= 0) {
        var t = getAbsTime();
        activeBurnSub = -1;
        startHLS(Number(audioSel.value || 0), t, forceTranscode, -1);
      } else {
        applyTextSubtitle('local');
      }
    };
    reader.readAsText(f);
  });

  fetch('/api/media/probe?path=' + mediaPath, { cache: 'no-store' })
    .then(function(r){
      if (!r.ok) return r.text().then(function(t){ throw new Error(t || ('HTTP ' + r.status)); });
      return r.json();
    })
    .then(function(res){
      probeData = res.probe || {};
      if (probeData.duration > 0) {
        totalDuration = probeData.duration;
        totTimeEl.textContent = fmtClock(totalDuration);
      }

      var audios = probeData.audio || [];
      audioSel.innerHTML = '';
      if (audios.length === 0) {
        audioSel.innerHTML = '<option value="0">Default Audio</option>';
      } else {
        audios.forEach(function(a){
          var o = document.createElement('option');
          o.value = String(a.audioIndex);
          o.textContent = a.label;
          audioSel.appendChild(o);
        });
      }

      var subs = probeData.subtitles || [];
      var exts = res.external || [];
      var firstTextSubVal = '';
      exts.forEach(function(es){
        var o = document.createElement('option');
        o.value = 'ext:' + es.path;
        o.textContent = 'PC Subtitle: ' + es.name;
        subSel.appendChild(o);
        if (!firstTextSubVal) firstTextSubVal = o.value;
      });
      subs.forEach(function(st){
        var o = document.createElement('option');
        if (st.isText) {
          o.value = 'emb:' + st.streamIndex;
          o.textContent = 'Embedded: ' + st.label;
          if (!firstTextSubVal) firstTextSubVal = o.value;
        } else if (st.isImage && res.ffmpegReady) {
          o.value = 'img:' + st.streamIndex;
          o.textContent = 'Embedded: ' + st.label + ' (burn-in)';
        } else {
          o.disabled = true;
          o.textContent = 'Embedded: ' + st.label + ' (unsupported)';
        }
        subSel.appendChild(o);
      });

      if (firstTextSubVal) {
        subSel.value = firstTextSubVal;
      }

      var vc = (probeData.videoCodec || '').toLowerCase();
      var autoTranscode = !!probeData.needsTranscode;
      if ((vc === 'hevc' || vc === 'h265') && !browserSupportsHevc()) {
        autoTranscode = true;
      }
      if (autoTranscode) forceTranscode = true;

      if (probeData.directPlay && !autoTranscode) {
        isHlsMode = false;
        video.src = directUrl;
        setStatus(res.ffmpegReady ? 'Direct Play (0% CPU, original file).' : 'Direct Play (install ffmpeg.exe in bin\\ for MKV multi-audio & HLS).');
        if (firstTextSubVal) applyTextSubtitle(firstTextSubVal);
      } else if (res.ffmpegReady) {
        startHLS(0, 0, autoTranscode, -1);
      } else {
        isHlsMode = false;
        video.src = directUrl;
        setStatus('Direct Play (ffmpeg.exe not found in bin\\).');
        if (firstTextSubVal) applyTextSubtitle(firstTextSubVal);
      }
    })
    .catch(function(err){
      isHlsMode = false;
      audioSel.innerHTML = '<option value="0">Default Audio</option>';
      video.src = directUrl;
      setStatus('Probe failed (' + String(err && err.message ? err.message : err) + ') — using direct playback.');
    });
})();
</script></body></html>`

	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write([]byte(htmlOut))
}
