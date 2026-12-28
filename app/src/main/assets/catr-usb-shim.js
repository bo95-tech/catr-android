/* Catr USB bridge shim.
   Injected by the Catr USB Android app before the page runs.
   It gives the page a WebUSB-compatible navigator.usb backed by Android's USB host API,
   which can detach the ch341 kernel driver - something a web page cannot do.
   In a normal browser window.CatrUSB does not exist and this script does nothing. */
(function () {
  'use strict';
  try {
    if (!window.CatrUSB || typeof window.CatrUSB.connect !== 'function') return;
    if (window.__catrUsbShimInstalled) return;
    window.__catrUsbShimInstalled = true;

    var seq = 0;
    var pending = {};

    function mkErr(name, message) {
      var e = new Error(message || name || 'USB error');
      e.name = name || 'Error';
      return e;
    }

    /* Native -> JS reply for one pending call. */
    window.__catrUsbResult = function (id, json) {
      var p = pending[id];
      if (!p) return;
      delete pending[id];
      var r;
      try { r = JSON.parse(json); } catch (err) { r = { ok: false, name: 'Error', message: 'bad bridge reply' }; }
      if (r && r.ok) { p.resolve(r.value); } else { p.reject(mkErr(r && r.name, r && r.message)); }
    };

    /* Native -> JS unsolicited event (unplug, error). */
    window.__catrUsbEvent = function (name, message) {
      try { console.log('[catr-usb] event ' + name + (message ? ': ' + message : '')); } catch (e) {}
    };

    function call(name, args) {
      return new Promise(function (resolve, reject) {
        var id = 'r' + (++seq);
        pending[id] = { resolve: resolve, reject: reject };
        try {
          if (name === 'connect') window.CatrUSB.connect(id, args[0] | 0);
          else if (name === 'claim') window.CatrUSB.claim(id, args[0] | 0);
          else if (name === 'release') window.CatrUSB.release(id, args[0] | 0);
          else if (name === 'controlOut') window.CatrUSB.controlOut(id, String(args[0]), String(args[1]), args[2] | 0, args[3] | 0, args[4] | 0, String(args[5] || ''));
          else if (name === 'controlIn') window.CatrUSB.controlIn(id, String(args[0]), String(args[1]), args[2] | 0, args[3] | 0, args[4] | 0, args[5] | 0);
          else if (name === 'bulkOut') window.CatrUSB.bulkOut(id, args[0] | 0, String(args[1] || ''));
          else if (name === 'bulkIn') window.CatrUSB.bulkIn(id, args[0] | 0, args[1] | 0, args[2] | 0);
          else if (name === 'close') window.CatrUSB.close(id);
          else {
            delete pending[id];
            reject(mkErr('NotSupportedError', 'unknown bridge call ' + name));
          }
        } catch (e) {
          delete pending[id];
          reject(mkErr('NetworkError', String((e && e.message) || e)));
        }
      });
    }

    function toBytes(data) {
      if (data === null || data === undefined) return new Uint8Array(0);
      if (data instanceof Uint8Array) return data;
      if (data instanceof ArrayBuffer) return new Uint8Array(data);
      if (data.buffer instanceof ArrayBuffer) return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
      return new Uint8Array(0);
    }

    function bytesToBase64(bytes) {
      var s = '';
      for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
      return btoa(s);
    }

    function base64ToBytes(b64) {
      var s = atob(b64 || '');
      var out = new Uint8Array(s.length);
      for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
      return out;
    }

    function bytesToHex(bytes) {
      var s = '';
      for (var i = 0; i < bytes.length; i++) {
        var h = bytes[i].toString(16);
        s += (h.length === 1 ? '0' + h : h);
      }
      return s;
    }

    /* The page keeps the chosen baud rate in its settings field; default 9600. */
    function currentBaud() {
      try {
        var el = document.getElementById('settingBaudRate');
        var v = el ? parseInt(el.value, 10) : 9600;
        if (v && v > 0) return v;
      } catch (e) {}
      return 9600;
    }

    function readInfo() {
      try { return JSON.parse(window.CatrUSB.info() || '{}'); } catch (e) { return {}; }
    }

    function buildDevice(info) {
      var endpoints = (info.endpoints || []).map(function (e) {
        return {
          endpointNumber: e.number,
          direction: e.direction,
          type: 'bulk',
          packetSize: 64
        };
      });
      var alt = {
        alternateSetting: 0,
        interfaceClass: typeof info.interfaceClass === 'number' ? info.interfaceClass : 255,
        interfaceSubclass: 0,
        interfaceProtocol: 0,
        interfaceName: info.interfaceName || '',
        endpoints: endpoints
      };
      var iface = {
        interfaceNumber: info.interfaceNumber || 0,
        alternate: alt,
        alternates: [alt],
        claimed: false
      };
      var cfg = {
        configurationValue: 1,
        configurationName: 'USB Serial',
        interfaces: [iface]
      };

      var dev = {
        vendorId: info.vendorId || 0,
        productId: info.productId || 0,
        productName: info.productName || 'USB Serial',
        manufacturerName: info.manufacturerName || '',
        serialNumber: info.serialNumber || '',
        deviceClass: 0,
        deviceSubclass: 0,
        deviceProtocol: 0,
        usbVersionMajor: 2,
        usbVersionMinor: 0,
        usbVersionSubminor: 0,
        configuration: null,
        configurations: [cfg],
        opened: false,

        open: function () {
          return call('connect', [currentBaud()]).then(function (v) {
            dev.opened = true;
            dev.configuration = cfg;
            if (v && v.endpoints) {
              endpoints.length = 0;
              v.endpoints.forEach(function (e) {
                endpoints.push({ endpointNumber: e.number, direction: e.direction, type: 'bulk', packetSize: 64 });
              });
            }
            if (v && typeof v.interfaceNumber === 'number') iface.interfaceNumber = v.interfaceNumber;
            return undefined;
          });
        },

        selectConfiguration: function (value) {
          dev.configuration = cfg;
          return Promise.resolve();
        },

        claimInterface: function (n) {
          return call('claim', [n | 0]).then(function () { iface.claimed = true; });
        },

        releaseInterface: function (n) {
          return call('release', [n | 0]).then(function () { iface.claimed = false; });
        },

        selectAlternateInterface: function () { return Promise.resolve(); },

        controlTransferOut: function (setup, data) {
          setup = setup || {};
          var bytes = toBytes(data);
          return call('controlOut', [
            setup.requestType || 'vendor',
            setup.recipient || 'device',
            setup.request | 0,
            setup.value | 0,
            setup.index | 0,
            bytesToHex(bytes)
          ]).then(function (v) {
            return { status: 'ok', bytesWritten: (v && typeof v.bytesWritten === 'number') ? v.bytesWritten : bytes.length };
          });
        },

        controlTransferIn: function (setup, length) {
          setup = setup || {};
          return call('controlIn', [
            setup.requestType || 'vendor',
            setup.recipient || 'device',
            setup.request | 0,
            setup.value | 0,
            setup.index | 0,
            length | 0
          ]).then(function (v) {
            var bytes = base64ToBytes((v && v.data) || '');
            return { status: 'ok', data: new DataView(bytes.buffer) };
          });
        },

        transferOut: function (endpointNumber, data) {
          var bytes = toBytes(data);
          return call('bulkOut', [endpointNumber | 0, bytesToBase64(bytes)]).then(function (v) {
            return { status: 'ok', bytesWritten: (v && typeof v.bytesWritten === 'number') ? v.bytesWritten : bytes.length };
          });
        },

        transferIn: function (endpointNumber, length) {
          return call('bulkIn', [endpointNumber | 0, length | 0, 5000]).then(function (v) {
            var bytes = base64ToBytes((v && v.data) || '');
            if (v && v.timeout) return { status: 'babble', data: new DataView(bytes.buffer) };
            return { status: 'ok', data: new DataView(bytes.buffer) };
          });
        },

        clearHalt: function () { return Promise.resolve({ status: 'ok' }); },
        reset: function () { return Promise.resolve(); },

        close: function () {
          return call('close', []).then(function () { dev.opened = false; dev.configuration = null; });
        }
      };
      return dev;
    }

    function filterMatches(info, filters) {
      if (!filters || !filters.length) return true;
      for (var i = 0; i < filters.length; i++) {
        var f = filters[i] || {};
        if (typeof f.vendorId === 'number' && f.vendorId !== info.vendorId) continue;
        if (typeof f.productId === 'number' && f.productId !== info.productId) continue;
        if (typeof f.classCode === 'number') continue;
        return true;
      }
      return false;
    }

    var usb = {
      getDevices: function () {
        var info = readInfo();
        return Promise.resolve(info && info.devicePresent ? [buildDevice(info)] : []);
      },

      requestDevice: function (options) {
        var info = readInfo();
        if (!info || !info.devicePresent) {
          return Promise.reject(mkErr('NotFoundError',
            'No compatible USB serial device found. Check the OTG cable and the plotter power, then tap connect again.'));
        }
        if (options && options.filters && !filterMatches(info, options.filters)) {
          return Promise.reject(mkErr('NotFoundError',
            'The connected device (VID ' + info.vendorId + ') does not match the requested filters.'));
        }
        return Promise.resolve(buildDevice(info));
      },

      addEventListener: function () {},
      removeEventListener: function () {},
      onconnect: null,
      ondisconnect: null
    };

    try {
      Object.defineProperty(navigator, 'usb', { value: usb, configurable: true, enumerable: true });
    } catch (e) {
      try {
        Object.defineProperty(Object.getPrototypeOf(navigator), 'usb', { value: usb, configurable: true });
      } catch (e2) {
        console.log('[catr-usb] could not install navigator.usb: ' + e2);
      }
    }

    window.CatrUSBShim = { version: '1.0', usb: usb, info: readInfo };
    console.log('[catr-usb] native USB bridge active; navigator.usb replaced. device=' + JSON.stringify(readInfo()));
  } catch (err) {
    try { console.log('[catr-usb] shim failed: ' + (err && err.message)); } catch (e) {}
  }
})();
