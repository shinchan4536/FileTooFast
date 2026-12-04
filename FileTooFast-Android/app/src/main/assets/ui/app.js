(function () {
  var state = null;
  var pinVisible = false;
  var activeMethod = 'chooser';
  var browserDev = 'laptop';
  var ftpDev = 'mobile';
  var flagBrowser = 'chrome';
  var pickerOpen = false;
  var toastTimer = null;

  var CHROME_FLAG = 'chrome://flags/#unsafely-treat-insecure-origin-as-secure';
  var EDGE_FLAG = 'edge://flags/#unsafely-treat-insecure-origin-as-secure';

  var $ = function (id) { return document.getElementById(id); };
  var toastEl = $('toast'), statusPill = $('statusPill'), statusText = $('statusText');
  var startView = $('startView'), startFolderName = $('startFolderName'), startFolderPath = $('startFolderPath');
  var togglePickerBtn = $('togglePickerBtn'), pickerDrawer = $('pickerDrawer'), drivesRow = $('drivesRow');
  var pickFolderBtn = $('pickFolderBtn'), scanNotice = $('scanNotice'), startBtn = $('startBtn');
  var permBtn = $('permBtn'), ffmpegLine = $('ffmpegLine');
  var liveView = $('liveView'), liveFolderName = $('liveFolderName'), liveAdapterLine = $('liveAdapterLine');
  var switchIpBtn = $('switchIpBtn'), stopBtn = $('stopBtn');
  var chooserPanel = $('chooserPanel'), chooseBrowserBtn = $('chooseBrowserBtn'), chooseFtpBtn = $('chooseFtpBtn');
  var chooserPinVal = $('chooserPinVal'), chooserPinToggle = $('chooserPinToggle'), chooserPinCopy = $('chooserPinCopy');
  var detailNav = $('detailNav'), backToChooserBtn = $('backToChooserBtn'), tabBrowserBtn = $('tabBrowserBtn'), tabFtpBtn = $('tabFtpBtn');
  var browserPanel = $('browserPanel'), qrImg = $('qrImg'), browserPinVal = $('browserPinVal');
  var browserPinToggle = $('browserPinToggle'), browserPinCopy = $('browserPinCopy'), httpAddr = $('httpAddr'), copyHttpBtn = $('copyHttpBtn');
  var brDevLaptopBtn = $('brDevLaptopBtn'), brDevMobileBtn = $('brDevMobileBtn'), brLaptopGuide = $('brLaptopGuide'), brMobileGuide = $('brMobileGuide');
  var flagChromeBtn = $('flagChromeBtn'), flagEdgeBtn = $('flagEdgeBtn'), flagUrlText = $('flagUrlText'), flagOriginText = $('flagOriginText');
  var copyFlagUrlBtn = $('copyFlagUrlBtn'), copyFlagOriginBtn = $('copyFlagOriginBtn'), flagCopyMsg = $('flagCopyMsg'), jumpToFtpBtn = $('jumpToFtpBtn');
  var ftpPanel = $('ftpPanel'), ftpAddr = $('ftpAddr'), copyFtpBtn = $('copyFtpBtn'), ftpHostVal = $('ftpHostVal');
  var copyFtpHostBtn = $('copyFtpHostBtn'), copyFtpPortBtn = $('copyFtpPortBtn'), copyFtpUserBtn = $('copyFtpUserBtn');
  var ftpPinVal = $('ftpPinVal'), ftpPinToggle = $('ftpPinToggle'), ftpPinCopy = $('ftpPinCopy');
  var ftpDevMobileBtn = $('ftpDevMobileBtn'), ftpDevLaptopBtn = $('ftpDevLaptopBtn'), ftpMobileGuide = $('ftpMobileGuide'), ftpLaptopGuide = $('ftpLaptopGuide');
  var cxHostInline = $('cxHostInline'), winFtpInline = $('winFtpInline'), macFtpInline = $('macFtpInline');

  function bridge() { return window.AndroidBridge; }

  function showToast(msg, isError) {
    toastEl.textContent = msg || '';
    toastEl.className = isError ? 'toast error' : 'toast';
    if (toastTimer) clearTimeout(toastTimer);
    if (msg) toastTimer = setTimeout(function () { toastEl.textContent = ''; }, 3500);
  }
  window.onNativeToast = showToast;

  function flashCopied(btn) {
    if (!btn) return;
    if (!btn.getAttribute('data-orig')) btn.setAttribute('data-orig', btn.textContent);
    btn.textContent = 'COPIED ✓';
    btn.classList.add('copied');
    clearTimeout(btn._t);
    btn._t = setTimeout(function () {
      btn.textContent = btn.getAttribute('data-orig') || 'COPY';
      btn.classList.remove('copied');
    }, 1800);
  }

  function copyText(val, label, btn, inlineEl, inlineMsg) {
    if (!val) { showToast('Start the server first', true); return; }
    if (bridge() && bridge().copyToClipboard) bridge().copyToClipboard(val);
    flashCopied(btn);
    showToast(label + ' copied');
    if (inlineEl && inlineMsg) {
      inlineEl.textContent = inlineMsg;
      inlineEl.classList.remove('hidden');
    }
  }

  function activeHostIP(st) {
    if (st && st.endpoints && st.endpoints.length > 0) {
      var ep = st.endpoints[st.endpointIdx || 0] || st.endpoints[0];
      if (ep && ep.ip) return ep.ip;
    }
    return '127.0.0.1';
  }

  function updatePins() {
    var shown = (state && state.running && state.pin) ? (pinVisible ? state.pin : '••••••••') : '••••••••';
    var lbl = pinVisible ? 'HIDE' : 'SHOW';
    chooserPinVal.textContent = shown; browserPinVal.textContent = shown; ftpPinVal.textContent = shown;
    chooserPinToggle.textContent = lbl; browserPinToggle.textContent = lbl; ftpPinToggle.textContent = lbl;
  }

  function updateMethodViews() {
    var inChooser = (activeMethod === 'chooser');
    chooserPanel.classList.toggle('hidden', !inChooser);
    detailNav.classList.toggle('hidden', inChooser);
    browserPanel.classList.toggle('hidden', activeMethod !== 'browser');
    ftpPanel.classList.toggle('hidden', activeMethod !== 'ftp');
    tabBrowserBtn.classList.toggle('active', activeMethod === 'browser');
    tabFtpBtn.classList.toggle('active', activeMethod === 'ftp');
  }

  function updateSubTabs() {
    brDevLaptopBtn.classList.toggle('active', browserDev === 'laptop');
    brDevMobileBtn.classList.toggle('active', browserDev === 'mobile');
    brLaptopGuide.classList.toggle('hidden', browserDev !== 'laptop');
    brMobileGuide.classList.toggle('hidden', browserDev !== 'mobile');
    ftpDevMobileBtn.classList.toggle('active', ftpDev === 'mobile');
    ftpDevLaptopBtn.classList.toggle('active', ftpDev === 'laptop');
    ftpMobileGuide.classList.toggle('hidden', ftpDev !== 'mobile');
    ftpLaptopGuide.classList.toggle('hidden', ftpDev !== 'laptop');
    flagChromeBtn.classList.toggle('active', flagBrowser === 'chrome');
    flagEdgeBtn.classList.toggle('active', flagBrowser === 'edge');
    flagUrlText.textContent = flagBrowser === 'edge' ? EDGE_FLAG : CHROME_FLAG;
  }

  function render(st) {
    var wasRunning = !!(state && state.running);
    state = st;
    if (!st) return;

    if (!wasRunning && st.running) {
      activeMethod = 'chooser';
      flagCopyMsg.classList.add('hidden');
    } else if (!st.running) {
      activeMethod = 'chooser';
    }

    statusPill.className = st.running ? 'status-pill online' : 'status-pill offline';
    statusText.textContent = st.running ? 'ONLINE' : 'OFFLINE';
    startView.classList.toggle('hidden', st.running);
    liveView.classList.toggle('hidden', !st.running);

    if (permBtn) permBtn.classList.toggle('hidden', !!st.hasStoragePerm);
    ffmpegLine.textContent = st.ffmpegStatus || st.engineStatus || '';

    startFolderName.textContent = st.sharedName || 'Internal Storage';
    startFolderPath.textContent = st.sharedPath || '';
    pickerDrawer.classList.toggle('hidden', !(!st.sharedPath || pickerOpen));
    togglePickerBtn.classList.toggle('hidden', !st.sharedPath);
    togglePickerBtn.textContent = pickerOpen ? 'DONE' : 'CHANGE';

    if (!st.sharedPath || st.scanSkippedRoot) {
      scanNotice.classList.add('hidden');
    } else if (st.hasRestricted) {
      scanNotice.classList.remove('hidden', 'clean');
      scanNotice.textContent = 'Contains ' + st.restrictedCount + ' system/game file(s) (' + (st.restrictedExts || []).join(', ') + ') — FTP Method is recommended.';
    } else {
      scanNotice.classList.remove('hidden');
      scanNotice.classList.add('clean');
      scanNotice.textContent = 'Ready for Browser Method or FTP Method.';
    }

    drivesRow.innerHTML = '';
    (st.quickFolders || []).forEach(function (qf) {
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'drive-pill' + ((st.sharedPath || '') === qf.path ? ' active' : '');
      b.textContent = qf.label;
      b.addEventListener('click', function () {
        pickerOpen = false;
        bridge().selectPath(qf.path);
      });
      drivesRow.appendChild(b);
    });

    var ip = activeHostIP(st);
    var count = (st.endpoints && st.endpoints.length) || 0;
    liveFolderName.textContent = 'Sharing: ' + (st.sharedName || '');
    liveAdapterLine.textContent = (st.adapterName || 'Local LAN') + (count > 1 ? (' (' + (st.endpointIdx + 1) + '/' + count + ')') : '') + ' · ' + ip;
    switchIpBtn.classList.toggle('hidden', count <= 1);

    if (st.qrDataUri) qrImg.src = st.qrDataUri;
    var httpVal = st.httpAddress || ('http://' + ip + ':8000');
    var ftpVal = st.ftpAddress || ('ftp://' + ip + ':2121');
    httpAddr.textContent = httpVal;
    flagOriginText.textContent = httpVal;
    ftpAddr.textContent = ftpVal;
    ftpHostVal.textContent = ip;
    cxHostInline.textContent = ip;
    winFtpInline.textContent = ftpVal;
    macFtpInline.textContent = ftpVal;

    updatePins();
    updateMethodViews();
    updateSubTabs();
  }
  window.onNativeState = render;

  togglePickerBtn.addEventListener('click', function () { pickerOpen = !pickerOpen; render(state); });
  pickFolderBtn.addEventListener('click', function () { pickerOpen = false; bridge().pickFolder(); });
  if (permBtn) permBtn.addEventListener('click', function () { bridge().requestStoragePermission(); });
  startBtn.addEventListener('click', function () { bridge().startServer(); });
  stopBtn.addEventListener('click', function () { pinVisible = false; bridge().stopServer(); });
  switchIpBtn.addEventListener('click', function () { bridge().switchIp(); });

  chooseBrowserBtn.addEventListener('click', function () { activeMethod = 'browser'; updateMethodViews(); });
  chooseFtpBtn.addEventListener('click', function () { activeMethod = 'ftp'; updateMethodViews(); });
  backToChooserBtn.addEventListener('click', function () { activeMethod = 'chooser'; updateMethodViews(); });
  tabBrowserBtn.addEventListener('click', function () { activeMethod = 'browser'; updateMethodViews(); });
  tabFtpBtn.addEventListener('click', function () { activeMethod = 'ftp'; updateMethodViews(); });
  jumpToFtpBtn.addEventListener('click', function () { activeMethod = 'ftp'; ftpDev = 'mobile'; updateMethodViews(); updateSubTabs(); });

  brDevLaptopBtn.addEventListener('click', function () { browserDev = 'laptop'; updateSubTabs(); });
  brDevMobileBtn.addEventListener('click', function () { browserDev = 'mobile'; updateSubTabs(); });
  ftpDevMobileBtn.addEventListener('click', function () { ftpDev = 'mobile'; updateSubTabs(); });
  ftpDevLaptopBtn.addEventListener('click', function () { ftpDev = 'laptop'; updateSubTabs(); });
  flagChromeBtn.addEventListener('click', function () { flagBrowser = 'chrome'; updateSubTabs(); });
  flagEdgeBtn.addEventListener('click', function () { flagBrowser = 'edge'; updateSubTabs(); });

  function togglePin() { pinVisible = !pinVisible; updatePins(); }
  chooserPinToggle.addEventListener('click', togglePin);
  browserPinToggle.addEventListener('click', togglePin);
  ftpPinToggle.addEventListener('click', togglePin);
  chooserPinCopy.addEventListener('click', function () { copyText(state && state.pin, 'Access PIN', this); });
  browserPinCopy.addEventListener('click', function () { copyText(state && state.pin, 'Access PIN', this); });
  ftpPinCopy.addEventListener('click', function () { copyText(state && state.pin, 'Access PIN', this); });

  copyHttpBtn.addEventListener('click', function () { copyText(state && state.httpAddress, 'Browser address', this); });
  copyFlagUrlBtn.addEventListener('click', function () {
    var link = flagBrowser === 'edge' ? EDGE_FLAG : CHROME_FLAG;
    copyText(link, 'Flag link', this, flagCopyMsg, 'Flag link copied! Open a new tab in ' + (flagBrowser === 'edge' ? 'Edge' : 'Chrome') + ', paste it, and press Enter.');
  });
  copyFlagOriginBtn.addEventListener('click', function () {
    copyText(state && state.httpAddress, 'Local IP address', this, flagCopyMsg, 'Local IP copied! Paste into the "Insecure origins treated as secure" box, select Enabled, and click Relaunch.');
  });

  copyFtpBtn.addEventListener('click', function () { copyText(state && state.ftpAddress, 'FTP address', this); });
  copyFtpHostBtn.addEventListener('click', function () { copyText(activeHostIP(state), 'FTP Host IP', this); });
  copyFtpPortBtn.addEventListener('click', function () { copyText('2121', 'FTP Port', this); });
  copyFtpUserBtn.addEventListener('click', function () { copyText('filetoofast', 'FTP Username', this); });

  window.addEventListener('DOMContentLoaded', function () {
    if (bridge() && bridge().getState) {
      render(JSON.parse(bridge().getState()));
    }
  });
})();
