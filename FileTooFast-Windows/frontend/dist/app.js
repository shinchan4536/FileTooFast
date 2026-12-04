(function () {
  var state = null;
  var pinVisible = false;
  var selectedMethod = ''; // '' | 'browser' | 'ftp'
  var browserDevice = 'pc'; // 'pc' | 'mobile'
  var ftpDevice = 'mobile'; // 'mobile' | 'pc'
  var toastTimer = null;

  var FLAG_URL = 'chrome://flags/#unsafely-treat-insecure-origin-as-secure';

  // Header & Views
  var toastEl = document.getElementById('toast');
  var statusPill = document.getElementById('statusPill');
  var statusText = document.getElementById('statusText');
  var startView = document.getElementById('startView');
  var liveView = document.getElementById('liveView');

  // Start Screen
  var startFolderName = document.getElementById('startFolderName');
  var startFolderPath = document.getElementById('startFolderPath');
  var drivesRow = document.getElementById('drivesRow');
  var pickFolderBtn = document.getElementById('pickFolderBtn');
  var startBtn = document.getElementById('startBtn');
  var startBtnText = document.getElementById('startBtnText');
  var ffmpegLine = document.getElementById('ffmpegLine');

  // Live Bar & Method Chooser
  var liveFolderName = document.getElementById('liveFolderName');
  var liveAdapter = document.getElementById('liveAdapter');
  var switchIpBtn = document.getElementById('switchIpBtn');
  var stopBtn = document.getElementById('stopBtn');
  var restrictedHint = document.getElementById('restrictedHint');
  var methodPrompt = document.getElementById('methodPrompt');
  var pickBrowserBtn = document.getElementById('pickBrowserBtn');
  var pickFtpBtn = document.getElementById('pickFtpBtn');

  // Browser Panel
  var browserPanel = document.getElementById('browserPanel');
  var qrBox = document.getElementById('qrBox');
  var qrImg = document.getElementById('qrImg');
  var httpAddr = document.getElementById('httpAddr');
  var copyHttpBtn = document.getElementById('copyHttpBtn');
  var browserPinVal = document.getElementById('browserPinVal');
  var browserPinToggle = document.getElementById('browserPinToggle');
  var browserPinCopy = document.getElementById('browserPinCopy');
  var browserTabPc = document.getElementById('browserTabPc');
  var browserTabMobile = document.getElementById('browserTabMobile');
  var browserPcGuide = document.getElementById('browserPcGuide');
  var browserMobileGuide = document.getElementById('browserMobileGuide');
  var flagUrlVal = document.getElementById('flagUrlVal');
  var copyFlagBtn = document.getElementById('copyFlagBtn');
  var localOriginVal = document.getElementById('localOriginVal');
  var copyOriginBtn = document.getElementById('copyOriginBtn');
  var jumpToFtpBtn = document.getElementById('jumpToFtpBtn');

  // FTP Panel
  var ftpPanel = document.getElementById('ftpPanel');
  var ftpUrlVal = document.getElementById('ftpUrlVal');
  var copyFtpUrlBtn = document.getElementById('copyFtpUrlBtn');
  var ftpHostVal = document.getElementById('ftpHostVal');
  var copyFtpHostBtn = document.getElementById('copyFtpHostBtn');
  var copyFtpPortBtn = document.getElementById('copyFtpPortBtn');
  var copyFtpUserBtn = document.getElementById('copyFtpUserBtn');
  var ftpPinVal = document.getElementById('ftpPinVal');
  var ftpPinToggle = document.getElementById('ftpPinToggle');
  var ftpPinCopy = document.getElementById('ftpPinCopy');
  var ftpTabMobile = document.getElementById('ftpTabMobile');
  var ftpTabPc = document.getElementById('ftpTabPc');
  var ftpMobileGuide = document.getElementById('ftpMobileGuide');
  var ftpPcGuide = document.getElementById('ftpPcGuide');

  function api() {
    return window.go && window.go.main && window.go.main.App;
  }

  function showToast(msg, isError) {
    toastEl.textContent = msg || '';
    toastEl.className = isError ? 'toast error' : 'toast';
    if (toastTimer) clearTimeout(toastTimer);
    if (msg) {
      toastTimer = setTimeout(function () { toastEl.textContent = ''; }, 3600);
    }
  }

  function flashButton(btn) {
    if (!btn) return;
    if (!btn.getAttribute('data-label')) {
      btn.setAttribute('data-label', btn.textContent);
    }
    btn.textContent = 'COPIED';
    btn.classList.add('copied');
    clearTimeout(btn._t);
    btn._t = setTimeout(function () {
      btn.textContent = btn.getAttribute('data-label') || 'COPY';
      btn.classList.remove('copied');
    }, 1800);
  }

  function fallbackCopy(text, onDone) {
    var ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    try { document.execCommand('copy'); } catch (e) {}
    ta.remove();
    if (onDone) onDone();
  }

  function copyValue(val, btn, toastMsg) {
    if (!val) {
      showToast('Nothing to copy yet', true);
      return;
    }
    var done = function () {
      flashButton(btn);
      showToast(toastMsg || 'Copied to clipboard');
    };
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(val).then(done).catch(function () {
        fallbackCopy(val, done);
      });
    } else {
      fallbackCopy(val, done);
    }
  }

  function getActiveHostIP(st) {
    if (!st) return '';
    if (st.endpoints && st.endpoints.length > 0) {
      var ep = st.endpoints[st.endpointIdx || 0] || st.endpoints[0];
      if (ep && ep.ip) return ep.ip;
    }
    if (st.httpAddress) {
      return st.httpAddress.replace(/^https?:\/\//, '').split(':')[0];
    }
    return '127.0.0.1';
  }

  function updatePinDisplays() {
    var val = (state && state.running && state.pin)
      ? (pinVisible ? state.pin : '••••••••')
      : '••••••••';
    var btnLbl = pinVisible ? 'HIDE' : 'SHOW';

    browserPinVal.textContent = val;
    ftpPinVal.textContent = val;
    browserPinToggle.textContent = btnLbl;
    ftpPinToggle.textContent = btnLbl;
  }

  function updateMethodPanels() {
    pickBrowserBtn.classList.toggle('active', selectedMethod === 'browser');
    pickFtpBtn.classList.toggle('active', selectedMethod === 'ftp');

    browserPanel.classList.toggle('hidden', selectedMethod !== 'browser');
    ftpPanel.classList.toggle('hidden', selectedMethod !== 'ftp');

    methodPrompt.textContent = selectedMethod
      ? 'SWITCH TRANSFER METHOD'
      : 'CHOOSE HOW TO CONNECT';
  }

  function updateDeviceTabs() {
    browserTabPc.classList.toggle('active', browserDevice === 'pc');
    browserTabMobile.classList.toggle('active', browserDevice === 'mobile');
    browserPcGuide.classList.toggle('hidden', browserDevice !== 'pc');
    browserMobileGuide.classList.toggle('hidden', browserDevice !== 'mobile');

    ftpTabMobile.classList.toggle('active', ftpDevice === 'mobile');
    ftpTabPc.classList.toggle('active', ftpDevice === 'pc');
    ftpMobileGuide.classList.toggle('hidden', ftpDevice !== 'mobile');
    ftpPcGuide.classList.toggle('hidden', ftpDevice !== 'pc');
  }

  function render(st) {
    state = st;
    if (!st) return;

    statusPill.className = st.running ? 'status-pill online' : 'status-pill offline';
    statusText.textContent = st.running ? 'ONLINE' : 'OFFLINE';

    startView.classList.toggle('hidden', st.running);
    liveView.classList.toggle('hidden', !st.running);

    // Start screen values
    startFolderName.textContent = st.sharedName || 'No drive or folder selected';
    startFolderPath.textContent = st.sharedPath || 'Pick a drive below or choose a folder';
    ffmpegLine.textContent = st.ffmpegStatus || '';
    startBtnText.textContent = st.sharedPath ? 'START SERVER' : 'CHOOSE FOLDER & START';

    drivesRow.innerHTML = '';
    var drives = st.drives || [];
    var currentLower = (st.sharedPath || '').toLowerCase();
    drives.forEach(function (d) {
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'drive-pill' + (currentLower === d.toLowerCase() ? ' active' : '');
      b.textContent = d;
      b.addEventListener('click', function () {
        api().SelectPath(d).then(function (ns) {
          render(ns);
          showToast('Selected drive ' + d);
        }).catch(function (err) {
          showToast(String(err), true);
        });
      });
      drivesRow.appendChild(b);
    });

    if (!st.running) {
      return;
    }

    // Live screen values
    var count = (st.endpoints && st.endpoints.length) || 0;
    liveFolderName.textContent = st.sharedName || st.sharedPath || 'Shared Folder';
    liveAdapter.textContent = st.adapterName
      ? ('Adapter: ' + st.adapterName + (count > 1 ? ' (' + (st.endpointIdx + 1) + '/' + count + ')' : ''))
      : 'Local LAN active';
    switchIpBtn.classList.toggle('hidden', count <= 1);

    if (st.hasRestricted && !st.scanSkippedRoot) {
      var exts = (st.restrictedExts || []).join(', ');
      restrictedHint.textContent = 'Detected ' + st.restrictedCount + ' system/game file(s) (' + exts + '). Use the FTP Method for 100% raw folder transfer with 0s finalizing.';
      restrictedHint.classList.remove('hidden');
    } else {
      restrictedHint.classList.add('hidden');
    }

    // Browser panel values
    if (st.qrDataUri) {
      qrImg.src = st.qrDataUri;
      qrBox.classList.remove('hidden');
    } else {
      qrBox.classList.add('hidden');
    }
    httpAddr.textContent = st.httpAddress || '';
    flagUrlVal.textContent = FLAG_URL;
    localOriginVal.textContent = st.httpAddress || '';

    // FTP panel values
    ftpUrlVal.textContent = st.ftpAddress || '';
    ftpHostVal.textContent = getActiveHostIP(st);

    updatePinDisplays();
    updateMethodPanels();
    updateDeviceTabs();
  }

  // Server Control Events
  pickFolderBtn.addEventListener('click', function () {
    api().PickFolder().then(function (ns) {
      render(ns);
      if (ns && ns.sharedPath) showToast('Selected: ' + ns.sharedName);
    }).catch(function (err) {
      showToast(String(err), true);
    });
  });

  startBtn.addEventListener('click', function () {
    if (!api()) return;
    var launch = function () {
      api().StartServer().then(function (ns) {
        selectedMethod = '';
        pinVisible = false;
        render(ns);
        showToast('Server is live — pick Browser Method or FTP Method below');
      }).catch(function (err) {
        showToast(String(err), true);
      });
    };

    if (!state || !state.sharedPath) {
      api().PickFolder().then(function (ns) {
        render(ns);
        if (ns && ns.sharedPath) {
          launch();
        } else {
          showToast('Pick a drive or folder first', true);
        }
      }).catch(function (err) {
        showToast(String(err), true);
      });
    } else {
      launch();
    }
  });

  stopBtn.addEventListener('click', function () {
    api().StopServer().then(function (ns) {
      selectedMethod = '';
      pinVisible = false;
      render(ns);
      showToast('Server stopped');
    });
  });

  switchIpBtn.addEventListener('click', function () {
    api().SwitchIP().then(function (ns) {
      render(ns);
      showToast('Switched to ' + (ns.adapterName || 'next adapter'));
    });
  });

  // Method Chooser Events
  pickBrowserBtn.addEventListener('click', function () {
    selectedMethod = 'browser';
    updateMethodPanels();
  });

  pickFtpBtn.addEventListener('click', function () {
    selectedMethod = 'ftp';
    updateMethodPanels();
  });

  jumpToFtpBtn.addEventListener('click', function () {
    selectedMethod = 'ftp';
    ftpDevice = 'mobile';
    updateMethodPanels();
    updateDeviceTabs();
  });

  // Device Sub-Tab Events
  browserTabPc.addEventListener('click', function () {
    browserDevice = 'pc';
    updateDeviceTabs();
  });
  browserTabMobile.addEventListener('click', function () {
    browserDevice = 'mobile';
    updateDeviceTabs();
  });
  ftpTabMobile.addEventListener('click', function () {
    ftpDevice = 'mobile';
    updateDeviceTabs();
  });
  ftpTabPc.addEventListener('click', function () {
    ftpDevice = 'pc';
    updateDeviceTabs();
  });

  // Copy & PIN Events
  function togglePin() {
    pinVisible = !pinVisible;
    updatePinDisplays();
  }
  browserPinToggle.addEventListener('click', togglePin);
  ftpPinToggle.addEventListener('click', togglePin);

  copyHttpBtn.addEventListener('click', function () {
    copyValue(state && state.httpAddress, copyHttpBtn, 'Browser address copied — paste into Chrome/Edge');
  });
  browserPinCopy.addEventListener('click', function () {
    copyValue(state && state.pin, browserPinCopy, '8-digit PIN copied');
  });
  copyFlagBtn.addEventListener('click', function () {
    copyValue(FLAG_URL, copyFlagBtn, 'Chrome flag link copied — open a new tab and paste it');
  });
  copyOriginBtn.addEventListener('click', function () {
    copyValue(state && state.httpAddress, copyOriginBtn, 'Local IP address copied — paste into the Chrome flag box');
  });

  copyFtpUrlBtn.addEventListener('click', function () {
    copyValue(state && state.ftpAddress, copyFtpUrlBtn, 'FTP address copied — paste into File Explorer or Finder');
  });
  copyFtpHostBtn.addEventListener('click', function () {
    copyValue(getActiveHostIP(state), copyFtpHostBtn, 'FTP Host IP copied');
  });
  copyFtpPortBtn.addEventListener('click', function () {
    copyValue('2121', copyFtpPortBtn, 'FTP Port (2121) copied');
  });
  copyFtpUserBtn.addEventListener('click', function () {
    copyValue('filetoofast', copyFtpUserBtn, 'FTP Username (filetoofast) copied');
  });
  ftpPinCopy.addEventListener('click', function () {
    copyValue(state && state.pin, ftpPinCopy, 'FTP Password (PIN) copied');
  });

  window.addEventListener('DOMContentLoaded', function () {
    if (api()) {
      api().GetState().then(render);
    }
  });
})();