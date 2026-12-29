package com.operax.browser.core

/**
 * WebView MediaDevices adapter that exposes processed DARK HUB frames
 * injected via MediaProjectionService as the primary Android mobile camera
 * for all third-party websites (including strict-CSP banking & KYC SDKs such as
 * Unico Check / AcessoBio, FaceTec, iProov, Caf/Certiface, Serpro, and Mercado Pago) inside OPeRaX.
 *
 * Output characteristics:
 * - Zero borders, zero watermarks, zero overlaid text (edge-to-edge cover fill)
 * - Authentic Android Camera2 profile (64-char hex deviceId/groupId, resizeMode='none', 30fps,
 *   portrait-aware constraint resolution, WeakMap-isolated metadata, native toString() masking)
 * - Closed ShadowDOM media container invisible to document.querySelector('video') & MutationObserver
 * - 3-Tier zero-stutter video pipeline: HTTP Range stream -> Native bridge chunked Blob -> Sequential batch decode
 * - Preserves natural optical fidelity on VIDEO sources (no artificial wobble/flashes corrupting 3D liveness)
 */
object VirtualCameraShim {
    const val STREAM_PATH_SUFFIX = "/__operax_virtual_cam__/stream"

    val DOCUMENT_START_SCRIPT: String = """
        (function installVirtualCamOnWindow(targetWin) {
          var w = targetWin || window;
          if (!w || w.__operaxVirtualCamInstalled) return;
          try {
            Object.defineProperty(w, '__operaxVirtualCamInstalled', {
              value: true,
              configurable: false,
              enumerable: false,
              writable: false
            });
          } catch (e) {
            w.__operaxVirtualCamInstalled = true;
          }
          var doc = w.document;
          var nav = w.navigator;

          var FRONT_DEV_ID = '8f4c2a91e0b73d5519c46a82f0e3b71d4c9a2e6f1805b3d7a92c4e61f0b83d25';
          var BACK_DEV_ID  = '3b7e91c4a2086f5d1e83b490c72a5d6e8f14c3b9a072d5e8c1f4a6b903d7e218';
          var FRONT_GRP_ID = '6a1d84e92c50f3b7d149a6e803c2f5b79d4e1a80c6b3f295d7e4a1c809f6b234';
          var BACK_GRP_ID  = '2e9b47c18d35a0f6b284e7c915d0a3f8b6c2e947d1a5f083b7c9e246a1d8f503';
          var LEGACY_FRONT_ID = 'darkhub-virtual-cam';
          var LEGACY_BACK_ID  = 'darkhub-virtual-cam-back';

          function isKnownVirtualDeviceId(id) {
            return id === FRONT_DEV_ID || id === BACK_DEV_ID || id === LEGACY_FRONT_ID || id === LEGACY_BACK_ID;
          }

          function isBackVirtualDeviceId(id) {
            return id === BACK_DEV_ID || id === LEGACY_BACK_ID;
          }

          var maskedFns = typeof WeakMap === 'function' ? new WeakMap() : null;
          var vTrackMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;
          var vStreamMetaMap = typeof WeakMap === 'function' ? new WeakMap() : null;

          if (!w.__operaxToStringPatched && w.Function && w.Function.prototype && typeof w.Function.prototype.toString === 'function') {
            w.__operaxToStringPatched = true;
            var origFnToString = w.Function.prototype.toString;
            var patchedToString = function() {
              if (maskedFns && maskedFns.has(this)) {
                return 'function ' + maskedFns.get(this) + '() { [native code] }';
              }
              return origFnToString.call(this);
            };
            if (maskedFns) maskedFns.set(patchedToString, 'toString');
            try {
              Object.defineProperty(w.Function.prototype, 'toString', {
                value: patchedToString,
                configurable: true,
                writable: true
              });
            } catch (e) {}
          }

          function maskAsNative(fn, nativeName) {
            if (maskedFns && typeof fn === 'function') {
              maskedFns.set(fn, nativeName || fn.name || '');
            }
            return fn;
          }

          function defineFn(obj, prop, fn, nativeName) {
            if (!obj) return;
            maskAsNative(fn, nativeName || prop);
            try {
              Object.defineProperty(obj, prop, {
                value: fn,
                configurable: true,
                writable: true
              });
            } catch (e) {
              try { obj[prop] = fn; } catch (e2) {}
            }
          }

          function getBridge() {
            try {
              if (w.OPeRaXMediaBridge && typeof w.OPeRaXMediaBridge.getVirtualCameraConfigJson === 'function') {
                return w.OPeRaXMediaBridge;
              }
            } catch (e) {}
            try {
              if (window.OPeRaXMediaBridge && typeof window.OPeRaXMediaBridge.getVirtualCameraConfigJson === 'function') {
                return window.OPeRaXMediaBridge;
              }
            } catch (e) {}
            try {
              if (w.top && w.top !== w && w.top.OPeRaXMediaBridge) {
                return w.top.OPeRaXMediaBridge;
              }
            } catch (e) {}
            return null;
          }

          if (typeof w.chrome === 'undefined') {
            try {
              Object.defineProperty(w, 'chrome', {
                value: { app: {} },
                configurable: true,
                writable: true
              });
            } catch (e) {}
          }

          var __cachedBridgeCfg = null;
          var __lastBridgeReadMs = 0;
          var __studioRevision = 0;
          var __activeStudioRepainters = [];
          var __relayedImageDataUrl = '';
          var __relayedImageSessionKey = '';
          var __relayedVideoDataUrl = '';
          var __lastRelayPollMs = 0;
          var __relayInFlight = false;
          var __relaySeq = 0;
          var __relayPending = {};
          var __camPermState = 'prompt';
          var __camPermKnown = false;
          var __camPermStatuses = [];
          var __camPermWaiters = [];

          function isStrictKycHost() {
            try {
              var h = (w.location && w.location.hostname ? String(w.location.hostname) : '').toLowerCase();
              if (!h) return false;
              var markers = [
                'daycoval', 'mercadolivre', 'mercadopago', 'unico', 'acessobio',
                'facetec', 'iproov', 'certiface', 'caf.io', 'serpro', 'santander',
                'bradesco', 'itau', 'nubank', 'bancointer', 'c6bank', 'caixa.gov',
                'bb.com.br', 'picpay', 'pagbank', 'pagseguro', 'bancosafra', 'cetelem'
              ];
              for (var i = 0; i < markers.length; i++) {
                if (h.indexOf(markers[i]) >= 0) return true;
              }
            } catch (e) {}
            return false;
          }

          function notifyCameraPermissionLocal(origin, state) {
            var next = (state === 'granted' || state === 'denied') ? state : 'prompt';
            __camPermState = next;
            __camPermKnown = true;
            for (var si = 0; si < __camPermStatuses.length; si++) {
              var stObj = __camPermStatuses[si];
              if (stObj && stObj.state !== next) {
                stObj.state = next;
                try {
                  var ev = new Event('change');
                  if (typeof stObj.onchange === 'function') stObj.onchange(ev);
                  if (typeof stObj.dispatchEvent === 'function') stObj.dispatchEvent(ev);
                } catch (e) {}
              }
            }
            if (next === 'granted' || next === 'denied') {
              var waiters = __camPermWaiters.slice();
              __camPermWaiters = [];
              for (var wi = 0; wi < waiters.length; wi++) {
                try { waiters[wi](next); } catch (e) {}
              }
            }
            try {
              if (w.frames && w.frames.length) {
                for (var fi = 0; fi < w.frames.length; fi++) {
                  try {
                    w.frames[fi].postMessage({
                      __operax_vcam_cam_perm: true,
                      origin: origin || '',
                      state: next
                    }, '*');
                  } catch (e) {}
                }
              }
            } catch (e) {}
          }

          w.__operaxNotifyCameraPermission = function(origin, state) {
            notifyCameraPermissionLocal(origin, state);
          };

          function broadcastStudioToChildFrames(parsedStudio, rev) {
            try {
              if (!w.frames || !w.frames.length) return;
              for (var fi = 0; fi < w.frames.length; fi++) {
                try {
                  w.frames[fi].postMessage({
                    __operax_vcam_studio: parsedStudio,
                    __studioSeq: rev || __studioRevision
                  }, '*');
                } catch (e) {}
              }
            } catch (e) {}
          }

          function applyIncomingStudioUpdate(rawStudio, incomingSeq) {
            try {
              var parsedStudio = typeof rawStudio === 'string' ? JSON.parse(rawStudio) : rawStudio;
              if (!parsedStudio || typeof parsedStudio !== 'object') return;
              if (!__cachedBridgeCfg) {
                readConfig(true);
              }
              if (!__cachedBridgeCfg) {
                __cachedBridgeCfg = { enabled: true, hasSession: true };
              }
              __cachedBridgeCfg.studio = parsedStudio;
              __lastBridgeReadMs = Date.now();
              if (typeof incomingSeq === 'number' && incomingSeq > __studioRevision) {
                __studioRevision = incomingSeq;
              } else {
                __studioRevision++;
              }
              for (var ri = 0; ri < __activeStudioRepainters.length; ri++) {
                try { __activeStudioRepainters[ri](); } catch (e) {}
              }
              broadcastStudioToChildFrames(parsedStudio, __studioRevision);
            } catch (e) {}
          }

          // Top/bridge-owning frame responds to sandboxed/cross-origin child iframes via postMessage
          if (!w.__operaxVcamRelayResponderInstalled) {
            w.__operaxVcamRelayResponderInstalled = true;
            try {
              w.addEventListener('message', function(ev) {
                try {
                  var d = ev && ev.data;
                  if (!d || typeof d !== 'object') return;
                  if (d.__operax_vcam_studio && typeof d.__operax_vcam_studio === 'object') {
                    applyIncomingStudioUpdate(d.__operax_vcam_studio, d.__studioSeq);
                    return;
                  }
                  if (d.__operax_vcam_cam_perm) {
                    notifyCameraPermissionLocal(d.origin || '', d.state || 'prompt');
                    return;
                  }
                  if (d.__operax_vcam_cam_req) {
                    var cbr = getBridge();
                    if (cbr && typeof cbr.requestNativeCameraPermission === 'function') {
                      var reqOrig = String(d.origin || (w.location && w.location.origin) || '');
                      cbr.requestNativeCameraPermission(reqOrig);
                    }
                    return;
                  }
                  if (typeof d.__operax_vcam_req !== 'number') return;
                  var br = getBridge();
                  if (!br) return;
                  var cfgJson = br.getVirtualCameraConfigJson();
                  var imgUrl = '';
                  var vidUrl = '';
                  var camOrigin = String(d.origin || (w.location && w.location.origin) || '');
                  var camState = 'prompt';
                  var hasAndroidCam = false;
                  if (typeof br.getNativeCameraPermissionState === 'function') {
                    camState = br.getNativeCameraPermissionState(camOrigin) || 'prompt';
                  }
                  if (typeof br.hasAndroidCameraPermission === 'function') {
                    hasAndroidCam = Boolean(br.hasAndroidCameraPermission());
                  }
                  if (d.needImage && typeof br.getActiveImageDataUrl === 'function') {
                    imgUrl = br.getActiveImageDataUrl() || '';
                  }
                  if (d.needVideo && typeof br.getVideoFrameDataUrl === 'function') {
                    vidUrl = br.getVideoFrameDataUrl(Number(d.elapsedMs) || 0) || '';
                  }
                  if (ev.source && typeof ev.source.postMessage === 'function') {
                    ev.source.postMessage({
                      __operax_vcam_res: d.__operax_vcam_req,
                      cfgJson: cfgJson,
                      imageDataUrl: imgUrl,
                      videoFrameDataUrl: vidUrl,
                      camPermState: camState,
                      hasAndroidCam: hasAndroidCam
                    }, '*');
                  }
                } catch (e) {}
              });
            } catch (e) {}
          }

          // Child frame listens for relay responses
          if (!w.__operaxVcamRelayClientInstalled) {
            w.__operaxVcamRelayClientInstalled = true;
            try {
              w.addEventListener('message', function(ev) {
                try {
                  var d = ev && ev.data;
                  if (!d) return;
                  if (d.__operax_vcam_cam_perm) {
                    notifyCameraPermissionLocal(d.origin || '', d.state || 'prompt');
                    return;
                  }
                  if (typeof d.__operax_vcam_res !== 'number') return;
                  if (d.cfgJson) {
                    var nextCfg = JSON.parse(d.cfgJson);
                    var prevStudio = __cachedBridgeCfg && __cachedBridgeCfg.studio;
                    __cachedBridgeCfg = nextCfg;
                    if (prevStudio && (!nextCfg.studio || Object.keys(nextCfg.studio).length === 0)) {
                      __cachedBridgeCfg.studio = prevStudio;
                    }
                    __lastBridgeReadMs = Date.now();
                  }
                  if (typeof d.camPermState === 'string') {
                    __camPermState = (d.camPermState === 'granted' || d.camPermState === 'denied') ? d.camPermState : 'prompt';
                    __camPermKnown = true;
                  }
                  if (typeof d.imageDataUrl === 'string' && d.imageDataUrl.indexOf('data:') === 0) {
                    __relayedImageDataUrl = d.imageDataUrl;
                    if (__cachedBridgeCfg) {
                      __relayedImageSessionKey = (__cachedBridgeCfg.sessionId || '') + ':' + (__cachedBridgeCfg.sourceId || '');
                    }
                  }
                  if (typeof d.videoFrameDataUrl === 'string' && d.videoFrameDataUrl.indexOf('data:') === 0) {
                    __relayedVideoDataUrl = d.videoFrameDataUrl;
                  }
                  var resolver = __relayPending[d.__operax_vcam_res];
                  if (resolver) {
                    delete __relayPending[d.__operax_vcam_res];
                    resolver(__cachedBridgeCfg);
                  }
                } catch (e) {}
              });
            } catch (e) {}
          }

          function requestTopBridgeSync(opts, timeoutMs) {
            return new Promise(function(resolve) {
              var target = null;
              try {
                if (w.top && w.top !== w) target = w.top;
                else if (w.parent && w.parent !== w) target = w.parent;
              } catch (e) {}
              if (!target || typeof target.postMessage !== 'function') {
                resolve(__cachedBridgeCfg);
                return;
              }
              var reqId = ++__relaySeq;
              var settled = false;
              var timer = setTimeout(function() {
                if (!settled) {
                  settled = true;
                  delete __relayPending[reqId];
                  resolve(__cachedBridgeCfg);
                }
              }, timeoutMs || 220);
              __relayPending[reqId] = function(cfg) {
                if (!settled) {
                  settled = true;
                  clearTimeout(timer);
                  resolve(cfg);
                }
              };
              try {
                target.postMessage({
                  __operax_vcam_req: reqId,
                  origin: (w.location && w.location.origin) ? String(w.location.origin) : '',
                  needImage: Boolean(opts && opts.needImage),
                  needVideo: Boolean(opts && opts.needVideo),
                  elapsedMs: (opts && opts.elapsedMs) || 0
                }, '*');
              } catch (e) {
                if (!settled) {
                  settled = true;
                  clearTimeout(timer);
                  delete __relayPending[reqId];
                  resolve(__cachedBridgeCfg);
                }
              }
            });
          }

          function readConfig(forceRefresh) {
            try {
              var now = Date.now();
              if (!forceRefresh && __cachedBridgeCfg && (now - __lastBridgeReadMs) < 120) {
                return __cachedBridgeCfg;
              }
              var br = getBridge();
              if (!br || typeof br.getVirtualCameraConfigJson !== 'function') {
                return __cachedBridgeCfg;
              }
              var parsed = JSON.parse(br.getVirtualCameraConfigJson());
              __cachedBridgeCfg = parsed;
              __lastBridgeReadMs = now;
              return parsed;
            } catch (e) {
              return __cachedBridgeCfg;
            }
          }

          function ensureConfigReady(forceRefresh) {
            var direct = readConfig(forceRefresh);
            if (getBridge()) {
              return Promise.resolve(direct);
            }
            if (direct && (!forceRefresh || (Date.now() - __lastBridgeReadMs) < 350)) {
              return Promise.resolve(direct);
            }
            return requestTopBridgeSync({ needImage: true, needVideo: false, elapsedMs: 0 }, 240);
          }

          w.__operaxOnStudioConfig = function(rawStudio) {
            applyIncomingStudioUpdate(rawStudio);
          };

          function hasActiveMediaSession(cfg) {
            return Boolean(cfg && cfg.enabled && cfg.hasSession && cfg.sessionId);
          }

          function shouldExposeVirtualCam(cfg) {
            return Boolean(cfg && cfg.enabled && (cfg.forcePrimary || hasActiveMediaSession(cfg)));
          }

          function normalizeStudio(raw) {
            var s = (raw && typeof raw === 'object') ? raw : {};
            return {
              zoom: Math.min(4, Math.max(0.4, Number(s.zoom) || 1)),
              panX: Math.min(100, Math.max(-100, Number(s.panX) || 0)),
              panY: Math.min(100, Math.max(-100, Number(s.panY) || 0)),
              rotationDeg: Math.min(180, Math.max(-180, Number(s.rotationDeg) || 0)),
              flipH: Boolean(s.flipH),
              flipV: Boolean(s.flipV),
              brightness: Math.min(0.6, Math.max(-0.6, Number(s.brightness) || 0)),
              contrast: Math.min(2.5, Math.max(0.3, s.contrast !== undefined ? Number(s.contrast) : 1)),
              saturation: Math.min(2.5, Math.max(0, s.saturation !== undefined ? Number(s.saturation) : 1)),
              temperature: Math.min(100, Math.max(-100, Number(s.temperature) || 0)),
              hue: Math.min(180, Math.max(-180, Number(s.hue) || 0)),
              vignette: Math.min(1, Math.max(0, Number(s.vignette) || 0)),
              motionMode: String(s.motionMode || 'none'),
              motionSpeed: Math.min(2.5, Math.max(0.2, Number(s.motionSpeed) || 1)),
              motionIntensity: Math.min(1, Math.max(0.1, s.motionIntensity !== undefined ? Number(s.motionIntensity) : 0.6)),
              freezeFrame: Boolean(s.freezeFrame),
              blackout: Boolean(s.blackout),
              fitMode: s.fitMode === 'contain' ? 'contain' : 'cover',
              mobileRealism: s.mobileRealism === undefined ? true : Boolean(s.mobileRealism),
              cameraFacing: s.cameraFacing === 'environment' ? 'environment' : 'user',
              playbackPaused: s.playbackPaused === undefined ? undefined : Boolean(s.playbackPaused),
              playbackLoop: s.playbackLoop === undefined ? undefined : Boolean(s.playbackLoop),
              playbackRate: s.playbackRate !== undefined ? Math.min(4, Math.max(0.25, Number(s.playbackRate) || 1)) : 1,
              seekToSec: (s.seekToSec !== undefined && isFinite(Number(s.seekToSec))) ? Math.max(0, Number(s.seekToSec)) : undefined,
              seekSeq: (s.seekSeq !== undefined && isFinite(Number(s.seekSeq))) ? Number(s.seekSeq) : undefined,
              trimStartSec: (s.trimStartSec !== undefined && isFinite(Number(s.trimStartSec))) ? Math.max(0, Number(s.trimStartSec)) : 0,
              trimEndSec: (s.trimEndSec !== undefined && isFinite(Number(s.trimEndSec)) && Number(s.trimEndSec) > 0) ? Number(s.trimEndSec) : undefined
            };
          }

          function makeDeviceObj(deviceId, label, groupId) {
            return {
              deviceId: deviceId,
              kind: 'videoinput',
              label: label,
              groupId: groupId,
              toJSON: function() {
                return {
                  deviceId: deviceId,
                  kind: 'videoinput',
                  label: label,
                  groupId: groupId
                };
              }
            };
          }

          function buildDeviceDescriptors(cfg) {
            var st = normalizeStudio(cfg && cfg.studio);
            var frontLabel = st.mobileRealism ? 'camera2 1, facing front' : 'camera2 1, facing front';
            var backLabel = st.mobileRealism ? 'camera2 0, facing back' : 'camera2 0, facing back';
            var front = makeDeviceObj(FRONT_DEV_ID, frontLabel, FRONT_GRP_ID);
            var back = makeDeviceObj(BACK_DEV_ID, backLabel, BACK_GRP_ID);
            return st.cameraFacing === 'environment' ? [back, front] : [front, back];
          }

          function extractRequestedDeviceId(videoConstraint) {
            if (!videoConstraint || typeof videoConstraint !== 'object') return null;
            var dev = videoConstraint.deviceId;
            if (typeof dev === 'string') return dev;
            if (Array.isArray(dev) && dev.length > 0) return dev[0];
            if (dev && typeof dev.exact === 'string') return dev.exact;
            if (dev && Array.isArray(dev.exact) && dev.exact.length > 0) return dev.exact[0];
            if (dev && typeof dev.ideal === 'string') return dev.ideal;
            if (dev && Array.isArray(dev.ideal) && dev.ideal.length > 0) return dev.ideal[0];
            return null;
          }

          function extractRequestedFacing(videoConstraint, fallbackFacing) {
            if (!videoConstraint || typeof videoConstraint !== 'object') return fallbackFacing;
            var reqDev = extractRequestedDeviceId(videoConstraint);
            if (isBackVirtualDeviceId(reqDev)) return 'environment';
            if (reqDev === FRONT_DEV_ID || reqDev === LEGACY_FRONT_ID) return 'user';
            var fm = videoConstraint.facingMode;
            var val = null;
            if (typeof fm === 'string') val = fm;
            else if (Array.isArray(fm) && fm.length > 0) val = fm[0];
            else if (fm && typeof fm.exact === 'string') val = fm.exact;
            else if (fm && typeof fm.ideal === 'string') val = fm.ideal;
            if (val === 'environment' || val === 'user') return val;
            return fallbackFacing;
          }

          function hasExactDim(v) {
            return Boolean(v && typeof v === 'object' && typeof v.exact === 'number' && isFinite(v.exact));
          }

          function extractMinDim(v) {
            if (v && typeof v === 'object' && typeof v.min === 'number' && isFinite(v.min)) return v.min;
            return null;
          }

          function extractDimVal(v) {
            if (typeof v === 'number' && isFinite(v)) return v;
            if (v && typeof v === 'object') {
              if (typeof v.exact === 'number' && isFinite(v.exact)) return v.exact;
              if (typeof v.ideal === 'number' && isFinite(v.ideal)) return v.ideal;
              if (typeof v.max === 'number' && isFinite(v.max)) return v.max;
              if (typeof v.min === 'number' && isFinite(v.min)) return v.min;
            }
            return null;
          }

          function clampEvenDim(v, minV, maxV) {
            var clamped = Math.min(maxV, Math.max(minV, Math.round(v)));
            return clamped % 2 === 0 ? clamped : clamped + 1;
          }

          function resolveMobileOutputSize(cfg, st, videoConstraint) {
            var wc = (videoConstraint && typeof videoConstraint === 'object') ? videoConstraint.width : null;
            var hc = (videoConstraint && typeof videoConstraint === 'object') ? videoConstraint.height : null;
            var reqW = extractDimVal(wc);
            var reqH = extractDimVal(hc);
            var exactW = hasExactDim(wc);
            var exactH = hasExactDim(hc);
            var minW = extractMinDim(wc);
            var minH = extractMinDim(hc);
            var reqAspect = (videoConstraint && typeof videoConstraint === 'object') ? extractDimVal(videoConstraint.aspectRatio) : null;
            var rawW = Math.max(160, Number(cfg.width) || 720);
            var rawH = Math.max(120, Number(cfg.height) || 1280);
            var isImage = String(cfg.mediaType || '').toUpperCase() === 'IMAGE';
            var viewportPortrait = (w.innerHeight && w.innerWidth) ? (w.innerHeight >= w.innerWidth) : true;
            var portraitPreferred = st.mobileRealism || isImage || rawH >= rawW || viewportPortrait;
            var kycHost = isStrictKycHost();
            var vpRatio = (w.innerWidth > 0 && w.innerHeight > 0) ? (w.innerWidth / w.innerHeight) : (720 / 1280);
            var autoPortraitAspect = (kycHost || portraitPreferred)
              ? Math.min(0.78, Math.max(0.52, vpRatio <= 1 ? vpRatio : (720 / 1280)))
              : (rawW / rawH);
            var baseAspect = (reqAspect && reqAspect > 0.25 && reqAspect < 4)
              ? reqAspect
              : (portraitPreferred ? autoPortraitAspect : (rawW / rawH));

            if (reqW && reqH) {
              var outW = reqW;
              var outH = reqH;
              // Banking KYC SDKs (FaceTec, Unico, Caf, Mercado Pago) commonly request ideal 1280x720 or 640x480;
              // on portrait mobile Camera2 Chrome swaps dimensions to portrait so the face isn't cropped inside the oval.
              if (!exactW && !exactH && portraitPreferred && outW > outH) {
                var tmp = outW;
                outW = outH;
                outH = tmp;
                if (minW && outW < minW) {
                  var scaleUpW = minW / outW;
                  outW = minW;
                  outH = Math.round(outH * scaleUpW);
                }
                if (minH && outH < minH) {
                  var scaleUpH = minH / outH;
                  outH = minH;
                  outW = Math.round(outW * scaleUpH);
                }
              }
              if (!exactW && !exactH) {
                var maxLong = 1280;
                var maxShort = 720;
                if (outH >= outW && (outW > maxShort || outH > maxLong)) {
                  var scaleDown = Math.min(maxShort / outW, maxLong / outH);
                  outW = Math.max(minW || 240, outW * scaleDown);
                  outH = Math.max(minH || 320, outH * scaleDown);
                }
              }
              return {
                width: clampEvenDim(outW, 240, 1920),
                height: clampEvenDim(outH, 240, 1920)
              };
            }
            if (reqW && !reqH) {
              var effW = (!exactW && portraitPreferred && reqW > 720) ? 720 : reqW;
              var compH = effW / baseAspect;
              return {
                width: clampEvenDim(effW, 240, 1280),
                height: clampEvenDim(compH, 240, 1280)
              };
            }
            if (!reqW && reqH) {
              var effH = (!exactH && portraitPreferred && reqH > 1280) ? 1280 : reqH;
              var compW = effH * baseAspect;
              return {
                width: clampEvenDim(compW, 240, 1280),
                height: clampEvenDim(effH, 240, 1280)
              };
            }
            if (portraitPreferred) {
              var autoW = 720;
              var autoH = clampEvenDim(autoW / baseAspect, 720, 1440);
              return { width: autoW, height: autoH };
            }
            return {
              width: clampEvenDim(rawW, 240, 1280),
              height: clampEvenDim(rawH, 240, 720)
            };
          }

          function ensureMediaDevices() {
            if (!nav) return null;
            if (!nav.mediaDevices) {
              try {
                Object.defineProperty(nav, 'mediaDevices', {
                  value: {},
                  configurable: true,
                  writable: true
                });
              } catch (e) {}
            }
            var md = nav.mediaDevices;
            if (md && typeof md.dispatchEvent !== 'function') {
              var listeners = {};
              md.addEventListener = function(type, fn) {
                if (!listeners[type]) listeners[type] = [];
                if (listeners[type].indexOf(fn) === -1) listeners[type].push(fn);
              };
              md.removeEventListener = function(type, fn) {
                if (!listeners[type]) return;
                listeners[type] = listeners[type].filter(function(f) { return f !== fn; });
              };
              md.dispatchEvent = function(evt) {
                var list = (evt && listeners[evt.type]) ? listeners[evt.type] : [];
                list.forEach(function(fn) {
                  try { fn(evt); } catch (e) {}
                });
                return true;
              };
            }
            return md;
          }

          var mediaDevices = ensureMediaDevices();
          if (!mediaDevices) return;

          var mdProto = w.MediaDevices && w.MediaDevices.prototype ? w.MediaDevices.prototype : null;
          var origEnumerateRaw = (mdProto && typeof mdProto.enumerateDevices === 'function')
            ? mdProto.enumerateDevices
            : (typeof mediaDevices.enumerateDevices === 'function' ? mediaDevices.enumerateDevices : null);
          var origEnumerate = origEnumerateRaw
            ? function() { return origEnumerateRaw.call(mediaDevices); }
            : function() { return Promise.resolve([]); };

          var origGetUserMediaRaw = (mdProto && typeof mdProto.getUserMedia === 'function')
            ? mdProto.getUserMedia
            : (typeof mediaDevices.getUserMedia === 'function' ? mediaDevices.getUserMedia : null);
          var origGetUserMedia = origGetUserMediaRaw
            ? function(c) { return origGetUserMediaRaw.call(mediaDevices, c); }
            : null;

          function safeEnumerateRaw() {
            return new Promise(function(res) {
              var settled = false;
              var timer = setTimeout(function() {
                if (!settled) { settled = true; res([]); }
              }, 1200);
              try {
                origEnumerate().then(function(list) {
                  if (!settled) {
                    settled = true;
                    clearTimeout(timer);
                    res(Array.isArray(list) ? list : []);
                  }
                }).catch(function() {
                  if (!settled) { settled = true; clearTimeout(timer); res([]); }
                });
              } catch (e) {
                if (!settled) { settled = true; clearTimeout(timer); res([]); }
              }
            });
          }

          var hookedEnumerateDevices = function() {
            return ensureConfigReady(true).then(function(cfg) {
              if (!shouldExposeVirtualCam(cfg)) {
                return safeEnumerateRaw().then(function(list) {
                  return list.filter(function(d) {
                    return d && !isKnownVirtualDeviceId(d.deviceId);
                  });
                });
              }

              var vCams = buildDeviceDescriptors(cfg);

              if (cfg.hideNativeCameras) {
                return safeEnumerateRaw().then(function(list) {
                  var nonVideo = list.filter(function(d) {
                    return d && d.kind !== 'videoinput';
                  });
                  return vCams.concat(nonVideo);
                });
              }

              return safeEnumerateRaw().then(function(list) {
                var devices = list.filter(function(d) {
                  if (!d) return false;
                  if (isKnownVirtualDeviceId(d.deviceId)) return false;
                  // Filter out unlabeled native videoinputs so banking SDKs never infer ungranted camera permissions
                  if (d.kind === 'videoinput' && !d.label) return false;
                  return true;
                });
                if (cfg.forcePrimary) {
                  return vCams.concat(devices);
                }
                return devices.concat(vCams);
              });
            });
          };
          defineFn(mediaDevices, 'enumerateDevices', hookedEnumerateDevices, 'enumerateDevices');
          if (mdProto) defineFn(mdProto, 'enumerateDevices', hookedEnumerateDevices, 'enumerateDevices');

          function readNativeImageDataUrl() {
            try {
              var br = getBridge();
              if (br && typeof br.getActiveImageDataUrl === 'function') {
                var u = br.getActiveImageDataUrl();
                if (u && u.indexOf('data:') === 0) return u;
              }
            } catch (e) {}
            return __relayedImageDataUrl || '';
          }

          function readNativeVideoFrameDataUrl(elapsedMs) {
            try {
              var br = getBridge();
              if (br && typeof br.getVideoFrameDataUrl === 'function') {
                var u = br.getVideoFrameDataUrl(Math.max(0, Math.round(elapsedMs || 0)));
                if (u && u.indexOf('data:') === 0) return u;
              }
            } catch (e) {}
            return __relayedVideoDataUrl || '';
          }

          function loadVideoBlobFromNativeBridge() {
            try {
              var br = getBridge();
              if (!br || typeof br.getCachedStreamMetaJson !== 'function' || typeof br.getCachedStreamChunkBase64 !== 'function') {
                return null;
              }
              var metaRaw = br.getCachedStreamMetaJson();
              if (!metaRaw) return null;
              var meta = JSON.parse(metaRaw);
              if (!meta || !meta.available || !meta.sizeBytes || meta.sizeBytes > 40 * 1024 * 1024) {
                return null;
              }
              var total = Number(meta.sizeBytes);
              var chunkSize = 256 * 1024;
              var parts = [];
              var offset = 0;
              while (offset < total) {
                var len = Math.min(chunkSize, total - offset);
                var b64 = br.getCachedStreamChunkBase64(offset, len);
                if (!b64) return null;
                var bin = atob(b64);
                var arr = new Uint8Array(bin.length);
                for (var i = 0; i < bin.length; i++) {
                  arr[i] = bin.charCodeAt(i);
                }
                parts.push(arr);
                offset += bin.length;
                if (bin.length <= 0) break;
              }
              if (parts.length === 0) return null;
              return new Blob(parts, { type: meta.mimeType || 'video/mp4' });
            } catch (e) {
              return null;
            }
          }

          function resolveStreamUrl(cfg) {
            var origin = w.location && w.location.origin;
            if (origin && origin !== 'null' && origin.indexOf('http') === 0) {
              return origin + '$STREAM_PATH_SUFFIX?sid=' +
                encodeURIComponent(cfg.sessionId) +
                '&src=' + encodeURIComponent(cfg.sourceId) +
                '&t=' + Date.now();
            }
            return 'https://operax.local$STREAM_PATH_SUFFIX?sid=' +
              encodeURIComponent(cfg.sessionId) +
              '&src=' + encodeURIComponent(cfg.sourceId) +
              '&t=' + Date.now();
          }

          function dataUrlToBlob(dataUrl) {
            try {
              var comma = dataUrl.indexOf(',');
              if (comma < 0) return null;
              var header = dataUrl.slice(0, comma);
              var b64 = dataUrl.slice(comma + 1);
              var mimeMatch = header.match(/data:([^;]+)/i);
              var mime = mimeMatch ? mimeMatch[1] : 'image/jpeg';
              var bin = atob(b64);
              var len = bin.length;
              var bytes = new Uint8Array(len);
              for (var i = 0; i < len; i++) {
                bytes[i] = bin.charCodeAt(i);
              }
              return new Blob([bytes], { type: mime });
            } catch (e) {
              return null;
            }
          }

          function drawCleanSensorBlack(ctx, width, height) {
            ctx.save();
            ctx.fillStyle = '#000000';
            ctx.fillRect(0, 0, width, height);
            ctx.restore();
          }

          function buildStaticColorFilter(st) {
            var filters = [];
            if (Math.abs(st.brightness) > 0.01) filters.push('brightness(' + (1 + st.brightness).toFixed(2) + ')');
            if (Math.abs(st.contrast - 1) > 0.02) filters.push('contrast(' + st.contrast.toFixed(2) + ')');
            if (Math.abs(st.saturation - 1) > 0.02) filters.push('saturate(' + st.saturation.toFixed(2) + ')');
            if (Math.abs(st.hue) >= 1) filters.push('hue-rotate(' + Math.round(st.hue) + 'deg)');
            if (st.temperature > 2) filters.push('sepia(' + (st.temperature / 180).toFixed(2) + ')');
            return filters.length > 0 ? filters.join(' ') : 'none';
          }

          // requestVideoFrameCallback shim for virtual MediaStream consumers (FaceTec, Unico v3+, Mercado Pago)
          if (!w.__operaxRvfcPatched && w.HTMLVideoElement && w.HTMLVideoElement.prototype) {
            w.__operaxRvfcPatched = true;
            var vidProto = w.HTMLVideoElement.prototype;
            var origRvfc = typeof vidProto.requestVideoFrameCallback === 'function' ? vidProto.requestVideoFrameCallback : null;
            var origCancelRvfc = typeof vidProto.cancelVideoFrameCallback === 'function' ? vidProto.cancelVideoFrameCallback : null;
            var customRvfcTimers = new Map();
            var customRvfcSeq = 1;

            defineFn(vidProto, 'requestVideoFrameCallback', function(cb) {
              var srcObj = null;
              try { srcObj = this.srcObject; } catch (e) {}
              var meta = (vStreamMetaMap && srcObj) ? vStreamMetaMap.get(srcObj) : null;
              if (meta && typeof cb === 'function') {
                var self = this;
                var handle = customRvfcSeq++;
                var waiter = {
                  active: true,
                  cb: cb,
                  video: self
                };
                customRvfcTimers.set(handle, waiter);
                meta.rvfcQueue.push({ handle: handle, waiter: waiter });
                return handle;
              }
              if (origRvfc) return origRvfc.call(this, cb);
              var selfVideo = this;
              return setTimeout(function() {
                try {
                  cb(performance.now(), {
                    presentationTime: performance.now(),
                    expectedDisplayTime: performance.now() + 33.3,
                    width: (selfVideo && selfVideo.videoWidth) || 720,
                    height: (selfVideo && selfVideo.videoHeight) || 1280,
                    mediaTime: (selfVideo && selfVideo.currentTime) || 0,
                    presentedFrames: 1
                  });
                } catch (e) {}
              }, 33);
            }, 'requestVideoFrameCallback');

            defineFn(vidProto, 'cancelVideoFrameCallback', function(handle) {
              var waiter = customRvfcTimers.get(handle);
              if (waiter) {
                waiter.active = false;
                customRvfcTimers.delete(handle);
                return;
              }
              if (origCancelRvfc) return origCancelRvfc.call(this, handle);
              clearTimeout(handle);
            }, 'cancelVideoFrameCallback');
          }

          function createVirtualCameraStream(initialCfg, constraints) {
            return new Promise(function(resolve, reject) {
              var initialStudio = normalizeStudio(initialCfg.studio);
              var videoConstraint = constraints && constraints.video;
              var outSize = resolveMobileOutputSize(initialCfg, initialStudio, videoConstraint);
              var width = outSize.width;
              var height = outSize.height;
              var reqFps = (videoConstraint && typeof videoConstraint === 'object') ? extractDimVal(videoConstraint.frameRate) : null;
              var baseFps = Number(initialCfg.fps) || 30;
              var fps = Math.min(60, Math.max(20, Math.round(reqFps || baseFps)));
              var activeFacing = extractRequestedFacing(videoConstraint, initialStudio.cameraFacing || 'user');
              var activeDeviceId = activeFacing === 'environment' ? BACK_DEV_ID : FRONT_DEV_ID;
              var activeGroupId = activeFacing === 'environment' ? BACK_GRP_ID : FRONT_GRP_ID;
              var label = activeFacing === 'environment' ? 'camera2 0, facing back' : 'camera2 1, facing front';

              var appliedConstraints = {
                width: width,
                height: height,
                frameRate: fps,
                facingMode: activeFacing,
                deviceId: activeDeviceId
              };

              // Isolated closed ShadowDOM host invisible to page querySelector('video') & body MutationObserver
              var hostParent = doc.documentElement || doc.body;
              var container = doc.createElement('span');
              container.style.cssText =
                'position:fixed;left:0;top:0;width:8px;height:8px;opacity:0.015;pointer-events:none;z-index:2147483646;overflow:hidden;';
              var renderHost = container;
              try {
                if (typeof container.attachShadow === 'function') {
                  renderHost = container.attachShadow({ mode: 'closed' });
                }
              } catch (e) {}

              var canvas = doc.createElement('canvas');
              canvas.width = width;
              canvas.height = height;
              var ctx = canvas.getContext('2d', { alpha: false }) || canvas.getContext('2d');
              if (!ctx) {
                reject(new DOMException('Canvas 2D indisponível para câmera virtual', 'NotReadableError'));
                return;
              }
              if (hostParent) {
                renderHost.appendChild(canvas);
                hostParent.appendChild(container);
              }

              var cachedVignetteCanvas = null;
              var cachedVignetteLevel = -1;
              var bakedImageCanvas = null;
              var bakedImageKey = '';

              var mediaEl = null;
              var imgBitmap = null;
              var videoFallbackBitmap = null;
              var activeObjectUrl = null;
              var imageLoadCallbacks = [];
              var videoReadyCallbacks = [];
              var isImage = false;
              var imgReady = false;
              var usingNativeDataUrl = false;
              var triedNativeBridgeBlob = false;
              var useNativeVideoBridgeFallback = false;
              var lastVideoBridgePollMs = 0;
              var lastDecodedVideoFrameKey = '';
              var inFlightVideoBitmapDecode = false;
              var videoAttachPerfMs = 0;
              var mediaLoadFailed = false;
              var lastMediaRetryMs = 0;
              var activeSessionKey = '';
              var rafId = null;
              var fallbackTimerId = null;
              var watchdogTimerId = null;
              var disposed = false;
              var hasPaintedFirstFrame = false;
              var hasPaintedRealContent = false;
              var startTimeMs = performance.now();
              var lastDrawPerfMs = 0;
              var lastForcedPaintMs = 0;
              var lastDrawnVideoTime = -1;
              var lastDrawnFallbackRef = null;
              var lastStudioDrawnKey = '';
              var lastAppliedSeekSeq = -1;
              var lastPauseState = null;
              var videoSeekOffsetMs = 0;
              var frozenElapsedSec = 0;
              var cachedCropRect = null;
              var cachedCropKey = '';
              var lastCropCheckMs = 0;
              var frameTicks = 0;
              var presentedFramesCount = 0;
              var streamMeta = { rvfcQueue: [] };
              var createdStreamRef = null;
              var lastConsumerFixMs = 0;

              function invalidateBakedImage() {
                bakedImageCanvas = null;
                bakedImageKey = '';
              }

              function notifyImageReady() {
                var cbs = imageLoadCallbacks.slice();
                imageLoadCallbacks = [];
                cbs.forEach(function(fn) {
                  try { fn(); } catch (e) {}
                });
              }

              function notifyVideoReady() {
                var cbs = videoReadyCallbacks.slice();
                videoReadyCallbacks = [];
                cbs.forEach(function(fn) {
                  try { fn(); } catch (e) {}
                });
              }

              function ensureBakedImage(imgEl, srcW, srcH, st) {
                var colorFilter = buildStaticColorFilter(st);
                var coolKey = st.temperature < -3 ? Math.round(st.temperature) : 0;
                var key = activeSessionKey + '|' + srcW + 'x' + srcH + '|' + colorFilter + '|' + coolKey;
                if (bakedImageCanvas && bakedImageKey === key) {
                  return bakedImageCanvas;
                }
                try {
                  var maxDim = 1280;
                  var ratio = Math.min(1, maxDim / Math.max(srcW, srcH));
                  var bw = Math.max(2, Math.round(srcW * ratio));
                  var bh = Math.max(2, Math.round(srcH * ratio));
                  var oc = bakedImageCanvas || doc.createElement('canvas');
                  if (oc.width !== bw) oc.width = bw;
                  if (oc.height !== bh) oc.height = bh;
                  var octx = oc.getContext('2d', { alpha: false }) || oc.getContext('2d');
                  if (!octx) return imgEl;
                  octx.save();
                  octx.clearRect(0, 0, bw, bh);
                  if (colorFilter !== 'none') {
                    octx.filter = colorFilter;
                  }
                  octx.drawImage(imgEl, 0, 0, bw, bh);
                  octx.restore();
                  if (st.temperature < -3) {
                    octx.save();
                    octx.fillStyle = 'rgba(56, 189, 248, ' + (Math.abs(st.temperature) / 520).toFixed(3) + ')';
                    octx.fillRect(0, 0, bw, bh);
                    octx.restore();
                  }
                  bakedImageCanvas = oc;
                  bakedImageKey = key;
                  return oc;
                } catch (e) {
                  return imgEl;
                }
              }

              function disposeCurrentMedia() {
                imgReady = false;
                usingNativeDataUrl = false;
                triedNativeBridgeBlob = false;
                useNativeVideoBridgeFallback = false;
                inFlightVideoBitmapDecode = false;
                lastDecodedVideoFrameKey = '';
                lastDrawnVideoTime = -1;
                lastDrawnFallbackRef = null;
                lastAppliedSeekSeq = -1;
                lastPauseState = null;
                videoSeekOffsetMs = 0;
                cachedCropRect = null;
                cachedCropKey = '';
                lastCropCheckMs = 0;
                mediaLoadFailed = false;
                invalidateBakedImage();
                if (imgBitmap) {
                  try {
                    if (typeof imgBitmap.close === 'function') imgBitmap.close();
                  } catch (e) {}
                  imgBitmap = null;
                }
                if (videoFallbackBitmap) {
                  try {
                    if (typeof videoFallbackBitmap.close === 'function') videoFallbackBitmap.close();
                  } catch (e) {}
                  videoFallbackBitmap = null;
                }
                if (activeObjectUrl) {
                  try { URL.revokeObjectURL(activeObjectUrl); } catch (e) {}
                  activeObjectUrl = null;
                }
                if (mediaEl) {
                  try {
                    if (!isImage && typeof mediaEl.pause === 'function') {
                      mediaEl.pause();
                    }
                    mediaEl.removeAttribute('src');
                    if (!isImage && typeof mediaEl.load === 'function') {
                      mediaEl.load();
                    }
                    if (mediaEl.parentNode) {
                      mediaEl.parentNode.removeChild(mediaEl);
                    }
                  } catch (e) {}
                }
                mediaEl = null;
              }

              function decodeNativeDataUrlToImage(dataUrl, fallbackUrl) {
                var blob = dataUrlToBlob(dataUrl);
                if (blob && typeof createImageBitmap === 'function') {
                  createImageBitmap(blob).then(function(bmp) {
                    if (disposed) {
                      try { bmp.close(); } catch (e) {}
                      return;
                    }
                    if (imgBitmap && typeof imgBitmap.close === 'function') {
                      try { imgBitmap.close(); } catch (e) {}
                    }
                    imgBitmap = bmp;
                    imgReady = true;
                    mediaLoadFailed = false;
                    usingNativeDataUrl = true;
                    invalidateBakedImage();
                    notifyImageReady();
                  }).catch(function() {
                    if (!mediaEl) return;
                    if (blob) {
                      try {
                        activeObjectUrl = URL.createObjectURL(blob);
                        mediaEl.removeAttribute('crossorigin');
                        mediaEl.src = activeObjectUrl;
                        return;
                      } catch (e2) {}
                    }
                    usingNativeDataUrl = false;
                    mediaEl.crossOrigin = 'anonymous';
                    mediaEl.src = fallbackUrl;
                  });
                  return;
                }
                if (mediaEl) {
                  if (blob) {
                    try {
                      activeObjectUrl = URL.createObjectURL(blob);
                      mediaEl.removeAttribute('crossorigin');
                      mediaEl.src = activeObjectUrl;
                      return;
                    } catch (e) {}
                  }
                  usingNativeDataUrl = false;
                  mediaEl.crossOrigin = 'anonymous';
                  mediaEl.src = fallbackUrl || dataUrl;
                }
              }

              function pollNativeVideoFallbackFrame(elapsedMs) {
                var dataUrl = readNativeVideoFrameDataUrl(elapsedMs);
                if (!dataUrl || inFlightVideoBitmapDecode) return;
                if (dataUrl === lastDecodedVideoFrameKey && videoFallbackBitmap) return;
                var blob = dataUrlToBlob(dataUrl);
                if (!blob || typeof createImageBitmap !== 'function') return;
                inFlightVideoBitmapDecode = true;
                lastDecodedVideoFrameKey = dataUrl;
                createImageBitmap(blob).then(function(bmp) {
                  inFlightVideoBitmapDecode = false;
                  if (disposed) {
                    try { bmp.close(); } catch (e) {}
                    return;
                  }
                  if (videoFallbackBitmap && typeof videoFallbackBitmap.close === 'function') {
                    try { videoFallbackBitmap.close(); } catch (e) {}
                  }
                  videoFallbackBitmap = bmp;
                  notifyVideoReady();
                }).catch(function() {
                  inFlightVideoBitmapDecode = false;
                });
              }

              function tryBridgeBlobUpgrade(vid) {
                if (!vid || triedNativeBridgeBlob) return false;
                triedNativeBridgeBlob = true;
                var bridgeBlob = loadVideoBlobFromNativeBridge();
                if (!bridgeBlob) return false;
                try {
                  if (activeObjectUrl) {
                    try { URL.revokeObjectURL(activeObjectUrl); } catch (e) {}
                  }
                  activeObjectUrl = URL.createObjectURL(bridgeBlob);
                  vid.removeAttribute('crossorigin');
                  vid.src = activeObjectUrl;
                  var vp = vid.play();
                  if (vp && typeof vp.catch === 'function') vp.catch(function() {});
                  return true;
                } catch (e) {
                  return false;
                }
              }

              function attachSessionMedia(cfg) {
                disposeCurrentMedia();
                if (!hasActiveMediaSession(cfg)) {
                  activeSessionKey = 'STANDBY';
                  return;
                }
                activeSessionKey = cfg.sessionId + ':' + cfg.sourceId + ':' + cfg.mediaType;
                isImage = String(cfg.mediaType || '').toUpperCase() === 'IMAGE';
                var streamSrc = resolveStreamUrl(cfg);

                if (isImage) {
                  var img = doc.createElement('img');
                  img.style.cssText = 'width:8px;height:8px;object-fit:cover;';
                  img.onload = function() {
                    imgReady = true;
                    mediaLoadFailed = false;
                    invalidateBakedImage();
                    notifyImageReady();
                  };
                  img.onerror = function() {
                    if (usingNativeDataUrl && streamSrc && img.src !== streamSrc) {
                      usingNativeDataUrl = false;
                      mediaLoadFailed = false;
                      img.crossOrigin = 'anonymous';
                      img.src = streamSrc;
                      return;
                    }
                    imgReady = false;
                    mediaLoadFailed = true;
                  };
                  mediaEl = img;
                  renderHost.appendChild(img);
                  var nativeDataUrl = readNativeImageDataUrl();
                  if (nativeDataUrl) {
                    usingNativeDataUrl = true;
                    decodeNativeDataUrlToImage(nativeDataUrl, streamSrc);
                  } else {
                    usingNativeDataUrl = false;
                    img.crossOrigin = 'anonymous';
                    img.src = streamSrc;
                  }
                } else {
                  videoAttachPerfMs = performance.now();
                  var vid = doc.createElement('video');
                  vid.style.cssText = 'width:8px;height:8px;object-fit:cover;';
                  vid.crossOrigin = 'anonymous';
                  vid.muted = true;
                  vid.playsInline = true;
                  vid.setAttribute('playsinline', 'true');
                  vid.setAttribute('webkit-playsinline', 'true');
                  vid.autoplay = true;
                  vid.loop = cfg.loop !== false;
                  vid.preload = 'auto';
                  var triedVideoFetchFallback = false;
                  vid.onloadeddata = function() {
                    mediaLoadFailed = false;
                    useNativeVideoBridgeFallback = false;
                    if (vid.videoWidth > 0) {
                      notifyVideoReady();
                    }
                  };
                  vid.onerror = function() {
                    // Tier 2A: Native bridge chunked local Blob (works in strict CSP / null-origin iframes)
                    if (tryBridgeBlobUpgrade(vid)) {
                      return;
                    }
                    // Tier 2B: Same-origin fetch -> Blob
                    if (!triedVideoFetchFallback && typeof w.fetch === 'function' && streamSrc) {
                      triedVideoFetchFallback = true;
                      w.fetch(streamSrc).then(function(res) {
                        if (!res.ok) throw new Error('status');
                        return res.blob();
                      }).then(function(blob) {
                        if (disposed || !mediaEl) return;
                        if (activeObjectUrl) {
                          try { URL.revokeObjectURL(activeObjectUrl); } catch (e) {}
                        }
                        activeObjectUrl = URL.createObjectURL(blob);
                        vid.removeAttribute('crossorigin');
                        vid.src = activeObjectUrl;
                        var vp = vid.play();
                        if (vp && typeof vp.catch === 'function') vp.catch(function() {});
                      }).catch(function() {
                        mediaLoadFailed = true;
                        useNativeVideoBridgeFallback = true;
                        pollNativeVideoFallbackFrame(0);
                      });
                      return;
                    }
                    // Tier 3: Fast sequential native frame ring buffer fallback
                    mediaLoadFailed = true;
                    useNativeVideoBridgeFallback = true;
                    pollNativeVideoFallbackFrame(0);
                  };
                  vid.src = streamSrc;
                  mediaEl = vid;
                  renderHost.appendChild(vid);
                  try {
                    var p = vid.play();
                    if (p && typeof p.catch === 'function') p.catch(function() {});
                  } catch (e) {}
                }
              }

              function detectContentCropRect(el, srcW, srcH, key, isImg) {
                var nowC = Date.now();
                if (cachedCropRect && cachedCropKey === key && (isImg || (nowC - lastCropCheckMs) < 2500)) {
                  return cachedCropRect;
                }
                lastCropCheckMs = nowC;
                var full = { sx: 0, sy: 0, sw: srcW, sh: srcH };
                if (!el || srcW < 64 || srcH < 64) {
                  cachedCropRect = full;
                  cachedCropKey = key;
                  return full;
                }
                try {
                  var probe = doc.createElement('canvas');
                  probe.width = 32;
                  probe.height = 32;
                  var pctx = probe.getContext('2d');
                  if (!pctx) return full;
                  pctx.drawImage(el, 0, 0, 32, 32);
                  var data = pctx.getImageData(0, 0, 32, 32).data;
                  function colIsBlack(x) {
                    var dark = 0;
                    for (var y = 0; y < 32; y++) {
                      var idx = (y * 32 + x) * 4;
                      if ((data[idx] + data[idx + 1] + data[idx + 2]) <= 42) dark++;
                    }
                    return dark >= 29;
                  }
                  function rowIsBlack(y) {
                    var dark = 0;
                    for (var x = 0; x < 32; x++) {
                      var idx = (y * 32 + x) * 4;
                      if ((data[idx] + data[idx + 1] + data[idx + 2]) <= 42) dark++;
                    }
                    return dark >= 29;
                  }
                  var left = 0;
                  while (left < 11 && colIsBlack(left)) left++;
                  var right = 0;
                  while (right < 11 && colIsBlack(31 - right)) right++;
                  var top = 0;
                  while (top < 11 && rowIsBlack(top)) top++;
                  var bottom = 0;
                  while (bottom < 11 && rowIsBlack(31 - bottom)) bottom++;

                  var trimL = (left >= 2 && right >= 2) ? Math.min(left, right) : 0;
                  var trimT = (top >= 2 && bottom >= 2) ? Math.min(top, bottom) : 0;
                  if (trimL > 0 || trimT > 0) {
                    var sx = Math.floor((trimL / 32) * srcW);
                    var sy = Math.floor((trimT / 32) * srcH);
                    var sw = Math.max(32, srcW - sx * 2);
                    var sh = Math.max(32, srcH - sy * 2);
                    cachedCropRect = { sx: sx, sy: sy, sw: sw, sh: sh };
                  } else {
                    cachedCropRect = full;
                  }
                  cachedCropKey = key;
                  return cachedCropRect;
                } catch (e) {
                  return full;
                }
              }

              function enforceConsumerVideoCover() {
                if (!createdStreamRef) return;
                var nowFix = Date.now();
                if ((nowFix - lastConsumerFixMs) < 900) return;
                lastConsumerFixMs = nowFix;
                try {
                  var videos = doc.querySelectorAll ? doc.querySelectorAll('video') : [];
                  for (var i = 0; i < videos.length; i++) {
                    var v = videos[i];
                    if (v && v.srcObject === createdStreamRef) {
                      var rect = v.getBoundingClientRect ? v.getBoundingClientRect() : null;
                      if (rect && rect.width > 80 && rect.height > 80) {
                        var cs = w.getComputedStyle ? w.getComputedStyle(v) : null;
                        var fit = cs ? cs.objectFit : '';
                        if (!fit || fit === 'contain' || fit === 'scale-down') {
                          var boxAspect = rect.width / rect.height;
                          var streamAspect = width / height;
                          var ratioDiff = Math.max(boxAspect / streamAspect, streamAspect / boxAspect);
                          if (ratioDiff <= 1.85 || isStrictKycHost()) {
                            v.style.objectFit = 'cover';
                            v.style.objectPosition = 'center center';
                          }
                        }
                      }
                    }
                  }
                } catch (e) {}
              }

              function drawStudioTransformed(el, rawSrcW, rawSrcH, st, elapsedSec, isBakedImg) {
                if (st.blackout) {
                  drawCleanSensorBlack(ctx, width, height);
                  hasPaintedRealContent = true;
                  return;
                }

                if (!el || !rawSrcW || !rawSrcH) {
                  drawCleanSensorBlack(ctx, width, height);
                  return;
                }

                // Do NOT short-circuit when freezeFrame=true so live zoom, pan, rotate, flip, color & seek still update immediately!
                var effectiveElapsed = st.freezeFrame ? frozenElapsedSec : elapsedSec;
                if (!st.freezeFrame) {
                  frozenElapsedSec = elapsedSec;
                }

                var drawSource = isBakedImg ? ensureBakedImage(el, rawSrcW, rawSrcH, st) : el;
                var srcW = (drawSource && drawSource.width) ? drawSource.width : rawSrcW;
                var srcH = (drawSource && drawSource.height) ? drawSource.height : rawSrcH;
                var crop = detectContentCropRect(drawSource, srcW, srcH, activeSessionKey + '|' + srcW + 'x' + srcH, isBakedImg);
                var effSrcW = crop.sw;
                var effSrcH = crop.sh;

                ctx.save();
                ctx.fillStyle = '#000000';
                ctx.fillRect(0, 0, width, height);

                var dynZoom = 1;
                var dynPanX = 0;
                var dynPanY = 0;
                var dynRot = 0;
                var aeDelta = 0;

                if (!st.freezeFrame && st.motionMode && st.motionMode !== 'none') {
                  var t = effectiveElapsed * st.motionSpeed;
                  var inten = st.motionIntensity;
                  if (st.motionMode === 'ken_burns') {
                    dynZoom = 1 + (0.14 * inten) * (0.5 - 0.5 * Math.cos(t * 0.9));
                    dynPanX = Math.sin(t * 0.45) * 6 * inten;
                    dynPanY = Math.cos(t * 0.35) * 4 * inten;
                  } else if (st.motionMode === 'pan_sweep') {
                    dynZoom = Math.max(1.12, st.zoom < 1.12 ? 1.15 : 1);
                    dynPanX = Math.sin(t * 0.8) * 18 * inten;
                  } else if (st.motionMode === 'breathe') {
                    dynZoom = 1 + (0.045 * inten) * Math.sin(t * 1.5);
                    dynPanY = Math.sin(t * 1.1) * 3.5 * inten;
                  } else if (st.motionMode === 'handheld') {
                    dynZoom = 1.03;
                    dynPanX = (Math.sin(t * 2.3) * 1.6 + Math.cos(t * 3.7) * 0.9) * inten;
                    dynPanY = (Math.cos(t * 2.1) * 1.4 + Math.sin(t * 4.1) * 0.8) * inten;
                    dynRot = Math.sin(t * 1.7) * 0.9 * inten;
                  }
                }

                // Apply micro-handheld breathing ONLY on static IMAGE sources; never distort/rotate real VIDEO liveness
                if (!st.freezeFrame && isBakedImg && st.mobileRealism) {
                  var mT = effectiveElapsed;
                  if (!st.motionMode || st.motionMode === 'none') {
                    dynZoom = Math.max(dynZoom, 1.018) * (1 + 0.002 * Math.sin(mT * 1.15));
                    dynPanX += Math.sin(mT * 0.85) * 0.25;
                    dynPanY += Math.cos(mT * 0.78) * 0.22;
                    dynRot += Math.sin(mT * 0.65) * 0.1;
                  } else {
                    dynZoom = Math.max(dynZoom, 1.015);
                  }
                  aeDelta = Math.sin(mT * 0.85) * 0.006;
                }

                var forceCover = isStrictKycHost() || st.fitMode !== 'contain';
                var baseScale = forceCover
                  ? Math.max(width / effSrcW, height / effSrcH)
                  : Math.min(width / effSrcW, height / effSrcH);
                var drawW = effSrcW * baseScale;
                var drawH = effSrcH * baseScale;
                var totalRad = ((st.rotationDeg + dynRot) * Math.PI) / 180;
                var totalZoom = st.zoom * dynZoom;
                var shiftX = ((st.panX + dynPanX) / 100) * (width * 0.45);
                var shiftY = ((st.panY + dynPanY) / 100) * (height * 0.45);

                if (forceCover) {
                  var cosA = Math.abs(Math.cos(totalRad));
                  var sinA = Math.abs(Math.sin(totalRad));
                  var rotCoverScale = Math.max(
                    (width * cosA + height * sinA) / drawW,
                    (width * sinA + height * cosA) / drawH
                  );
                  if (totalZoom < rotCoverScale) totalZoom = rotCoverScale;
                  var scaledW = drawW * totalZoom;
                  var scaledH = drawH * totalZoom;
                  var maxPanX = Math.max(0, (scaledW - (width * cosA + height * sinA)) / 2);
                  var maxPanY = Math.max(0, (scaledH - (width * sinA + height * cosA)) / 2);
                  shiftX = Math.min(maxPanX, Math.max(-maxPanX, shiftX));
                  shiftY = Math.min(maxPanY, Math.max(-maxPanY, shiftY));
                }

                if (!isBakedImg) {
                  var staticFilter = buildStaticColorFilter(st);
                  if (staticFilter !== 'none') {
                    ctx.filter = staticFilter;
                  }
                }

                ctx.translate(width / 2 + shiftX, height / 2 + shiftY);
                ctx.rotate(totalRad);
                ctx.scale((st.flipH ? -1 : 1) * totalZoom, (st.flipV ? -1 : 1) * totalZoom);

                try {
                  ctx.drawImage(drawSource, crop.sx, crop.sy, crop.sw, crop.sh, -drawW / 2, -drawH / 2, drawW, drawH);
                  hasPaintedRealContent = true;
                } catch (err) {}
                ctx.restore();

                if (!isBakedImg && st.temperature < -3) {
                  ctx.save();
                  ctx.fillStyle = 'rgba(56, 189, 248, ' + (Math.abs(st.temperature) / 520).toFixed(3) + ')';
                  ctx.fillRect(0, 0, width, height);
                  ctx.restore();
                }

                if (isBakedImg && Math.abs(aeDelta) > 0.002) {
                  ctx.save();
                  ctx.fillStyle = aeDelta > 0
                    ? 'rgba(255,255,255,' + Math.min(0.015, aeDelta).toFixed(3) + ')'
                    : 'rgba(0,0,0,' + Math.min(0.015, -aeDelta).toFixed(3) + ')';
                  ctx.fillRect(0, 0, width, height);
                  ctx.restore();
                }

                if (st.vignette > 0.02) {
                  if (!cachedVignetteCanvas || Math.abs(st.vignette - cachedVignetteLevel) > 0.015) {
                    try {
                      var vc = doc.createElement('canvas');
                      vc.width = width;
                      vc.height = height;
                      var vctx = vc.getContext('2d');
                      if (vctx) {
                        var grad = vctx.createRadialGradient(
                          width / 2,
                          height / 2,
                          Math.min(width, height) * (0.48 - st.vignette * 0.22),
                          width / 2,
                          height / 2,
                          Math.max(width, height) * 0.72
                        );
                        grad.addColorStop(0, 'rgba(0,0,0,0)');
                        grad.addColorStop(1, 'rgba(0,0,0,' + (st.vignette * 0.85).toFixed(3) + ')');
                        vctx.fillStyle = grad;
                        vctx.fillRect(0, 0, width, height);
                        cachedVignetteCanvas = vc;
                        cachedVignetteLevel = st.vignette;
                      }
                    } catch (e) {}
                  }
                  if (cachedVignetteCanvas) {
                    ctx.drawImage(cachedVignetteCanvas, 0, 0);
                  }
                }
              }

              var liveRepaintCb = null;

              function cleanup() {
                disposed = true;
                if (liveRepaintCb) {
                  __activeStudioRepainters = __activeStudioRepainters.filter(function(fn) { return fn !== liveRepaintCb; });
                  liveRepaintCb = null;
                }
                if (rafId !== null && typeof cancelAnimationFrame === 'function') {
                  cancelAnimationFrame(rafId);
                  rafId = null;
                }
                if (fallbackTimerId !== null) {
                  clearInterval(fallbackTimerId);
                  fallbackTimerId = null;
                }
                if (watchdogTimerId !== null) {
                  clearInterval(watchdogTimerId);
                  watchdogTimerId = null;
                }
                streamMeta.rvfcQueue = [];
                disposeCurrentMedia();
                if (container.parentNode) {
                  container.parentNode.removeChild(container);
                }
              }

              var activeStreamTrack = null;

              function flushRvfcQueue(nowPerf, mediaTimeSec) {
                if (!streamMeta.rvfcQueue || streamMeta.rvfcQueue.length === 0) return;
                var pending = streamMeta.rvfcQueue.splice(0, streamMeta.rvfcQueue.length);
                var frameMeta = {
                  presentationTime: nowPerf,
                  expectedDisplayTime: nowPerf + (1000 / fps),
                  width: width,
                  height: height,
                  mediaTime: mediaTimeSec || 0,
                  presentedFrames: presentedFramesCount
                };
                for (var i = 0; i < pending.length; i++) {
                  var item = pending[i];
                  if (item && item.waiter && item.waiter.active) {
                    item.waiter.active = false;
                    try { item.waiter.cb(nowPerf, frameMeta); } catch (e) {}
                  }
                }
              }

              function emitLiveTrackFrame(nowPerf, mediaTimeSec) {
                presentedFramesCount++;
                try {
                  if (activeStreamTrack && typeof activeStreamTrack.requestFrame === 'function') {
                    activeStreamTrack.requestFrame();
                  }
                } catch (e) {}
                flushRvfcQueue(nowPerf || performance.now(), mediaTimeSec || 0);
              }

              attachSessionMedia(initialCfg);

              var renderTick = function(nowPerf) {
                var preferredRoot = doc.documentElement || doc.body;
                if (preferredRoot && !container.isConnected) {
                  try { preferredRoot.appendChild(container); } catch (e) {}
                }

                var nowMs = Date.now();
                var perfNow = nowPerf || performance.now();
                var elapsedMs = Math.max(0, perfNow - startTimeMs);
                var elapsedSec = elapsedMs / 1000;

                if (!getBridge() && !__relayInFlight && (nowMs - __lastRelayPollMs) >= 50) {
                  __lastRelayPollMs = nowMs;
                  var activeSessKey = __cachedBridgeCfg ? ((__cachedBridgeCfg.sessionId || '') + ':' + (__cachedBridgeCfg.sourceId || '')) : '';
                  var needImgOnce = isImage && (!__relayedImageDataUrl || __relayedImageSessionKey !== activeSessKey);
                  var needVidFrame = !isImage && useNativeVideoBridgeFallback;
                  if (needImgOnce || needVidFrame || (nowMs - __lastBridgeReadMs) > 400) {
                    __relayInFlight = true;
                    requestTopBridgeSync({
                      needImage: needImgOnce,
                      needVideo: needVidFrame,
                      elapsedMs: elapsedMs
                    }, 180).then(function() {
                      __relayInFlight = false;
                    }, function() {
                      __relayInFlight = false;
                    });
                  }
                }

                var liveCfg = readConfig(false) || initialCfg;
                var desiredKey = hasActiveMediaSession(liveCfg)
                  ? (liveCfg.sessionId + ':' + liveCfg.sourceId + ':' + liveCfg.mediaType)
                  : 'STANDBY';
                if (desiredKey !== activeSessionKey) {
                  hasPaintedRealContent = false;
                  attachSessionMedia(liveCfg);
                }

                if (!hasActiveMediaSession(liveCfg)) {
                  if (!hasPaintedFirstFrame || (perfNow - lastForcedPaintMs) > 250) {
                    lastForcedPaintMs = perfNow;
                    drawCleanSensorBlack(ctx, width, height);
                    emitLiveTrackFrame(perfNow, elapsedSec);
                    hasPaintedFirstFrame = true;
                  }
                  return;
                }

                var st = normalizeStudio(liveCfg.studio);
                var studioKey = JSON.stringify(st) + '|' + __studioRevision;
                var shouldPauseVideo = Boolean(st.freezeFrame || st.playbackPaused || liveCfg.isPaused);
                var effectiveLoop = (st.playbackLoop !== undefined) ? Boolean(st.playbackLoop) : (liveCfg.loop !== false);

                if (isImage) {
                  if (!usingNativeDataUrl) {
                    var lateDataUrl = readNativeImageDataUrl();
                    if (lateDataUrl) {
                      usingNativeDataUrl = true;
                      mediaLoadFailed = false;
                      decodeNativeDataUrlToImage(lateDataUrl, resolveStreamUrl(liveCfg));
                    } else if (mediaEl && (mediaLoadFailed || !imgReady) && nowMs - lastMediaRetryMs > 1400) {
                      lastMediaRetryMs = nowMs;
                      mediaLoadFailed = false;
                      mediaEl.crossOrigin = 'anonymous';
                      mediaEl.src = resolveStreamUrl(liveCfg);
                    }
                  }
                  if (imgBitmap && imgBitmap.width > 0) {
                    drawStudioTransformed(imgBitmap, imgBitmap.width, imgBitmap.height, st, elapsedSec, true);
                  } else if (imgReady && mediaEl && mediaEl.naturalWidth > 0) {
                    drawStudioTransformed(mediaEl, mediaEl.naturalWidth, mediaEl.naturalHeight, st, elapsedSec, true);
                  } else {
                    drawCleanSensorBlack(ctx, width, height);
                  }
                  lastStudioDrawnKey = studioKey;
                  emitLiveTrackFrame(perfNow, elapsedSec);
                  lastForcedPaintMs = perfNow;
                } else {
                  var htmlVideoReady = Boolean(mediaEl && mediaEl.readyState >= 2 && mediaEl.videoWidth > 0);
                  if (htmlVideoReady) {
                    useNativeVideoBridgeFallback = false;
                    if (mediaEl.loop !== effectiveLoop) {
                      mediaEl.loop = effectiveLoop;
                    }
                    if (st.playbackRate && Math.abs(mediaEl.playbackRate - st.playbackRate) > 0.02) {
                      try { mediaEl.playbackRate = st.playbackRate; } catch (e) {}
                    }
                    if (st.seekSeq !== undefined && st.seekSeq !== lastAppliedSeekSeq && st.seekToSec !== undefined) {
                      lastAppliedSeekSeq = st.seekSeq;
                      try {
                        var maxSeek = (mediaEl.duration && isFinite(mediaEl.duration)) ? Math.max(0, mediaEl.duration - 0.04) : st.seekToSec;
                        mediaEl.currentTime = Math.min(maxSeek, Math.max(0, st.seekToSec));
                        lastDrawnVideoTime = -1;
                      } catch (e) {}
                    }
                    if (!shouldPauseVideo && st.trimEndSec && st.trimEndSec > st.trimStartSec && mediaEl.currentTime >= st.trimEndSec) {
                      if (effectiveLoop) {
                        try { mediaEl.currentTime = st.trimStartSec; lastDrawnVideoTime = -1; } catch (e) {}
                      } else {
                        try { mediaEl.pause(); } catch (e) {}
                      }
                    }
                    if (shouldPauseVideo !== lastPauseState) {
                      lastPauseState = shouldPauseVideo;
                      try {
                        if (shouldPauseVideo) {
                          mediaEl.pause();
                        } else if (!mediaEl.ended || effectiveLoop) {
                          if (mediaEl.ended && effectiveLoop) mediaEl.currentTime = st.trimStartSec || 0;
                          var playRes = mediaEl.play();
                          if (playRes && typeof playRes.catch === 'function') playRes.catch(function() {});
                        }
                      } catch (e) {}
                    } else if (!shouldPauseVideo && mediaEl.paused && !mediaEl.ended) {
                      try {
                        var playRes2 = mediaEl.play();
                        if (playRes2 && typeof playRes2.catch === 'function') playRes2.catch(function() {});
                      } catch (e) {}
                    }
                    var curVidTime = mediaEl.currentTime;
                    if (!hasPaintedRealContent || curVidTime !== lastDrawnVideoTime || studioKey !== lastStudioDrawnKey || (perfNow - lastForcedPaintMs) > 220) {
                      lastDrawnVideoTime = curVidTime;
                      lastStudioDrawnKey = studioKey;
                      lastForcedPaintMs = perfNow;
                      drawStudioTransformed(mediaEl, mediaEl.videoWidth, mediaEl.videoHeight, st, elapsedSec, false);
                      emitLiveTrackFrame(perfNow, curVidTime);
                    }
                  } else {
                    if (st.seekSeq !== undefined && st.seekSeq !== lastAppliedSeekSeq && st.seekToSec !== undefined) {
                      lastAppliedSeekSeq = st.seekSeq;
                      videoSeekOffsetMs = Math.max(0, Math.round(st.seekToSec * 1000)) - elapsedMs;
                      lastDecodedVideoFrameKey = '';
                    }
                    // Try local chunked bridge blob upgrade before hitting frame-by-frame fallback
                    if (!triedNativeBridgeBlob && (mediaLoadFailed || (perfNow - videoAttachPerfMs) > 900)) {
                      tryBridgeBlobUpgrade(mediaEl);
                    }
                    // Tier 3 fallback only if <video> still hasn't rendered after 1500ms or explicitly errored
                    if (mediaLoadFailed || (perfNow - videoAttachPerfMs) > 1500) {
                      useNativeVideoBridgeFallback = true;
                    }
                    if (useNativeVideoBridgeFallback && (!shouldPauseVideo || !lastDecodedVideoFrameKey) && (perfNow - lastVideoBridgePollMs) >= 16) {
                      lastVideoBridgePollMs = perfNow;
                      var effFallbackMs = Math.max(0, elapsedMs + videoSeekOffsetMs);
                      pollNativeVideoFallbackFrame(effFallbackMs);
                    }
                    if (videoFallbackBitmap && videoFallbackBitmap.width > 0) {
                      if (!hasPaintedRealContent || videoFallbackBitmap !== lastDrawnFallbackRef || studioKey !== lastStudioDrawnKey || (perfNow - lastForcedPaintMs) > 220) {
                        lastDrawnFallbackRef = videoFallbackBitmap;
                        lastStudioDrawnKey = studioKey;
                        lastForcedPaintMs = perfNow;
                        drawStudioTransformed(videoFallbackBitmap, videoFallbackBitmap.width, videoFallbackBitmap.height, st, elapsedSec, false);
                        emitLiveTrackFrame(perfNow, elapsedSec);
                      }
                    } else {
                      if (mediaEl && mediaLoadFailed && nowMs - lastMediaRetryMs > 2000) {
                        lastMediaRetryMs = nowMs;
                        mediaLoadFailed = false;
                        if (!tryBridgeBlobUpgrade(mediaEl)) {
                          mediaEl.src = resolveStreamUrl(liveCfg);
                          try {
                            var rp = mediaEl.play();
                            if (rp && typeof rp.catch === 'function') rp.catch(function() {});
                          } catch (e) {}
                        }
                      }
                      if (!hasPaintedFirstFrame || (perfNow - lastForcedPaintMs) > 250) {
                        lastForcedPaintMs = perfNow;
                        drawCleanSensorBlack(ctx, width, height);
                        emitLiveTrackFrame(perfNow, elapsedSec);
                      }
                    }
                  }
                }
                enforceConsumerVideoCover();
                hasPaintedFirstFrame = true;

                frameTicks++;
                if (frameTicks % 60 === 0) {
                  try {
                    var br = getBridge();
                    if (br && typeof br.notifyProjectionFrameRendered === 'function') {
                      br.notifyProjectionFrameRendered();
                    }
                  } catch (e) {}
                }
              };

              liveRepaintCb = function() {
                if (!disposed) {
                  var pNow = performance.now();
                  lastDrawPerfMs = pNow;
                  renderTick(pNow);
                }
              };
              __activeStudioRepainters.push(liveRepaintCb);

              var minFrameIntervalMs = Math.max(12, Math.floor(1000 / fps) - 2);
              var rafLoop = function(ts) {
                if (disposed) return;
                if (!lastDrawPerfMs || (ts - lastDrawPerfMs) >= minFrameIntervalMs) {
                  lastDrawPerfMs = ts;
                  renderTick(ts);
                }
                rafId = requestAnimationFrame(rafLoop);
              };
              if (typeof requestAnimationFrame === 'function') {
                rafId = requestAnimationFrame(rafLoop);
                watchdogTimerId = setInterval(function() {
                  if (disposed) return;
                  var nowP = performance.now();
                  if (!lastDrawPerfMs || (nowP - lastDrawPerfMs) > 140) {
                    lastDrawPerfMs = nowP;
                    renderTick(nowP);
                  }
                }, 150);
              } else {
                fallbackTimerId = setInterval(function() { renderTick(performance.now()); }, Math.max(16, Math.round(1000 / fps)));
              }

              function decorateVideoTrack(track, ownsLifecycle) {
                if (!track) return track;
                if (vTrackMetaMap) {
                  vTrackMetaMap.set(track, {
                    canvas: canvas,
                    ensureFrame: function() { renderTick(performance.now()); }
                  });
                }
                try {
                  Object.defineProperty(track, 'label', {
                    get: function() { return label; },
                    configurable: true
                  });
                } catch (e) {}
                try {
                  Object.defineProperty(track, 'muted', {
                    get: function() { return false; },
                    configurable: true
                  });
                } catch (e) {}

                var origSettings = typeof track.getSettings === 'function' ? track.getSettings.bind(track) : function() { return {}; };
                defineFn(track, 'getSettings', function() {
                  var base = origSettings() || {};
                  base.deviceId = activeDeviceId;
                  base.groupId = activeGroupId;
                  base.width = width;
                  base.height = height;
                  base.frameRate = fps;
                  base.aspectRatio = Number((width / height).toFixed(4));
                  base.facingMode = activeFacing;
                  base.resizeMode = 'none';
                  return base;
                }, 'getSettings');

                defineFn(track, 'getCapabilities', function() {
                  return {
                    deviceId: activeDeviceId,
                    groupId: activeGroupId,
                    width: { min: 160, max: 1920 },
                    height: { min: 120, max: 1280 },
                    aspectRatio: { min: 0.4, max: 2.2 },
                    frameRate: { min: 1, max: 60 },
                    facingMode: [activeFacing],
                    resizeMode: ['none', 'crop-and-scale'],
                    whiteBalanceMode: ['continuous'],
                    exposureMode: ['continuous'],
                    focusMode: ['continuous']
                  };
                }, 'getCapabilities');

                defineFn(track, 'getConstraints', function() {
                  return Object.assign({}, appliedConstraints);
                }, 'getConstraints');

                // Banking KYC SDKs (Unico / AcessoBio, Caf, FaceTec) call applyConstraints({ advanced: [{ focusMode: 'continuous' }] })
                defineFn(track, 'applyConstraints', function(nextConstraints) {
                  try {
                    if (nextConstraints && typeof nextConstraints === 'object') {
                      var reqFacing = extractRequestedFacing(nextConstraints, activeFacing);
                      if (reqFacing === 'environment' || reqFacing === 'user') {
                        activeFacing = reqFacing;
                        activeDeviceId = activeFacing === 'environment' ? BACK_DEV_ID : FRONT_DEV_ID;
                        activeGroupId = activeFacing === 'environment' ? BACK_GRP_ID : FRONT_GRP_ID;
                        label = activeFacing === 'environment' ? 'camera2 0, facing back' : 'camera2 1, facing front';
                      }
                      var reqFps = extractDimVal(nextConstraints.frameRate);
                      if (reqFps && reqFps >= 10) {
                        fps = Math.min(60, Math.max(15, Math.round(reqFps)));
                        minFrameIntervalMs = Math.max(12, Math.floor(1000 / fps) - 2);
                      }
                      appliedConstraints = Object.assign({}, appliedConstraints, nextConstraints, {
                        width: width,
                        height: height,
                        frameRate: fps,
                        facingMode: activeFacing,
                        deviceId: activeDeviceId
                      });
                    }
                  } catch (e) {}
                  return Promise.resolve();
                }, 'applyConstraints');

                var origClone = typeof track.clone === 'function' ? track.clone.bind(track) : null;
                if (origClone) {
                  defineFn(track, 'clone', function() {
                    return decorateVideoTrack(origClone(), false);
                  }, 'clone');
                }

                var origStop = track.stop.bind(track);
                defineFn(track, 'stop', function() {
                  if (ownsLifecycle) cleanup();
                  return origStop();
                }, 'stop');
                return track;
              }

              var finalizeStream = function() {
                renderTick(performance.now());
                var outStream = canvas.captureStream(fps);
                createdStreamRef = outStream;
                if (vStreamMetaMap) {
                  vStreamMetaMap.set(outStream, streamMeta);
                }
                var vTrack = outStream.getVideoTracks()[0];
                if (vTrack) {
                  activeStreamTrack = vTrack;
                  decorateVideoTrack(vTrack, true);
                }

                // Pump immediate live frames after captureStream() attaches so bank <video> hits readyState >= 2 without stalling
                emitLiveTrackFrame(performance.now(), 0);
                setTimeout(function() { if (!disposed) emitLiveTrackFrame(performance.now(), 0.03); }, 33);
                setTimeout(function() { if (!disposed) emitLiveTrackFrame(performance.now(), 0.06); }, 70);

                if (typeof outStream.clone === 'function') {
                  var origStreamClone = outStream.clone.bind(outStream);
                  defineFn(outStream, 'clone', function() {
                    var cloned = origStreamClone();
                    if (vStreamMetaMap) vStreamMetaMap.set(cloned, streamMeta);
                    var cv = cloned.getVideoTracks()[0];
                    if (cv) decorateVideoTrack(cv, false);
                    return cloned;
                  }, 'clone');
                }

                if (constraints && constraints.audio && origGetUserMedia) {
                  var audioResolved = false;
                  var audioFallbackTimer = setTimeout(function() {
                    if (!audioResolved) {
                      audioResolved = true;
                      resolve(outStream);
                    }
                  }, 2500);
                  origGetUserMedia({ audio: constraints.audio, video: false })
                    .then(function(audioStream) {
                      if (audioResolved) {
                        audioStream.getAudioTracks().forEach(function(at) { try { at.stop(); } catch (e) {} });
                        return;
                      }
                      audioResolved = true;
                      clearTimeout(audioFallbackTimer);
                      audioStream.getAudioTracks().forEach(function(at) {
                        outStream.addTrack(at);
                      });
                      resolve(outStream);
                    })
                    .catch(function() {
                      if (audioResolved) return;
                      audioResolved = true;
                      clearTimeout(audioFallbackTimer);
                      resolve(outStream);
                    });
                } else {
                  resolve(outStream);
                }
              };

              if (!hasActiveMediaSession(initialCfg)) {
                setTimeout(finalizeStream, 30);
              } else if (isImage) {
                var imgDone = false;
                var imgPollTimer = null;
                var finishImg = function() {
                  if (imgDone) return;
                  imgDone = true;
                  if (imgPollTimer !== null) {
                    clearInterval(imgPollTimer);
                    imgPollTimer = null;
                  }
                  finalizeStream();
                };
                imageLoadCallbacks.push(finishImg);
                if (imgReady) {
                  finishImg();
                } else {
                  imgPollTimer = setInterval(function() {
                    if (disposed || imgDone) {
                      clearInterval(imgPollTimer);
                      imgPollTimer = null;
                      return;
                    }
                    if (!usingNativeDataUrl) {
                      var freshUrl = readNativeImageDataUrl();
                      if (freshUrl) {
                        usingNativeDataUrl = true;
                        decodeNativeDataUrlToImage(freshUrl, resolveStreamUrl(initialCfg));
                      }
                    }
                  }, 75);
                  setTimeout(finishImg, 1800);
                }
              } else {
                var done = false;
                var vidProbeTimer = null;
                var onCanRender = function() {
                  if (done) return;
                  done = true;
                  if (vidProbeTimer !== null) {
                    clearInterval(vidProbeTimer);
                    vidProbeTimer = null;
                  }
                  finalizeStream();
                };
                videoReadyCallbacks.push(onCanRender);
                mediaEl.addEventListener('loadeddata', onCanRender, { once: true });
                mediaEl.addEventListener('canplay', onCanRender, { once: true });
                vidProbeTimer = setInterval(function() {
                  if (disposed || done) {
                    clearInterval(vidProbeTimer);
                    vidProbeTimer = null;
                    return;
                  }
                  var elapsedSinceAttach = performance.now() - videoAttachPerfMs;
                  if (elapsedSinceAttach > 700 && !triedNativeBridgeBlob) {
                    tryBridgeBlobUpgrade(mediaEl);
                  }
                  if (elapsedSinceAttach > 1350) {
                    useNativeVideoBridgeFallback = true;
                    pollNativeVideoFallbackFrame(0);
                  }
                }, 90);
                setTimeout(onCanRender, 1800);
              }
            });
          }

          var origSupportedRaw = (mdProto && typeof mdProto.getSupportedConstraints === 'function')
            ? mdProto.getSupportedConstraints
            : (typeof mediaDevices.getSupportedConstraints === 'function' ? mediaDevices.getSupportedConstraints : null);
          var hookedSupportedConstraints = function() {
            var s = origSupportedRaw ? (origSupportedRaw.call(mediaDevices) || {}) : {};
            s.width = true;
            s.height = true;
            s.aspectRatio = true;
            s.frameRate = true;
            s.facingMode = true;
            s.deviceId = true;
            s.groupId = true;
            s.resizeMode = true;
            s.focusMode = true;
            s.exposureMode = true;
            s.whiteBalanceMode = true;
            return s;
          };
          defineFn(mediaDevices, 'getSupportedConstraints', hookedSupportedConstraints, 'getSupportedConstraints');
          if (mdProto) defineFn(mdProto, 'getSupportedConstraints', hookedSupportedConstraints, 'getSupportedConstraints');

          function readNativeCameraPermissionState() {
            try {
              var br = getBridge();
              var orig = (w.location && w.location.origin) ? String(w.location.origin) : '';
              if (br && typeof br.getNativeCameraPermissionState === 'function') {
                var st = br.getNativeCameraPermissionState(orig);
                if (st === 'granted' || st === 'denied' || st === 'prompt') {
                  __camPermState = st;
                  __camPermKnown = true;
                  return st;
                }
              }
              if (br && typeof br.hasNativeCameraPermission === 'function') {
                var ok = Boolean(br.hasNativeCameraPermission(orig));
                if (ok) {
                  __camPermState = 'granted';
                  __camPermKnown = true;
                  return 'granted';
                }
              }
            } catch (e) {}
            return __camPermKnown ? __camPermState : 'prompt';
          }

          function readNativeCameraPermissionForOrigin() {
            return readNativeCameraPermissionState() === 'granted';
          }

          function readAndroidCameraPermission() {
            try {
              var br = getBridge();
              if (br && typeof br.hasAndroidCameraPermission === 'function') {
                return Boolean(br.hasAndroidCameraPermission());
              }
            } catch (e) {}
            return false;
          }

          function requestNativeCameraPermissionViaBridge() {
            var orig = (w.location && w.location.origin) ? String(w.location.origin) : '';
            try {
              var br = getBridge();
              if (br && typeof br.requestNativeCameraPermission === 'function') {
                br.requestNativeCameraPermission(orig);
                return true;
              }
            } catch (e) {}
            try {
              var target = (w.top && w.top !== w) ? w.top : ((w.parent && w.parent !== w) ? w.parent : null);
              if (target && typeof target.postMessage === 'function') {
                target.postMessage({ __operax_vcam_cam_req: true, origin: orig }, '*');
                return true;
              }
            } catch (e) {}
            return false;
          }

          function waitForNativeCameraDecision(timeoutMs) {
            var cur = readNativeCameraPermissionState();
            if (cur === 'granted') return Promise.resolve('granted');
            if (cur === 'denied') return Promise.resolve('denied');
            return new Promise(function(resolve) {
              var done = false;
              var pollId = setInterval(function() {
                var st = readNativeCameraPermissionState();
                if (st === 'granted' || st === 'denied') {
                  if (!done) {
                    done = true;
                    clearInterval(pollId);
                    clearTimeout(timerId);
                    resolve(st);
                  }
                }
              }, 220);
              var timerId = setTimeout(function() {
                if (!done) {
                  done = true;
                  clearInterval(pollId);
                  resolve(readNativeCameraPermissionState());
                }
              }, timeoutMs || 60000);
              __camPermWaiters.push(function(st) {
                if (!done) {
                  done = true;
                  clearInterval(pollId);
                  clearTimeout(timerId);
                  resolve(st);
                }
              });
            });
          }

          function ensureNativeCameraPermissionGate() {
            var st = readNativeCameraPermissionState();
            if (st === 'granted') {
              return Promise.resolve();
            }
            if (st === 'denied') {
              return Promise.reject(new DOMException('Permissão de câmera negada pelo usuário', 'NotAllowedError'));
            }
            if (!origGetUserMedia) {
              if (requestNativeCameraPermissionViaBridge()) {
                return waitForNativeCameraDecision(60000).then(function(dec) {
                  if (dec === 'granted') return;
                  throw new DOMException('Permissão de câmera negada pelo usuário', 'NotAllowedError');
                });
              }
              return Promise.resolve();
            }
            var triggerBridgeFallback = function(origErr) {
              if (readNativeCameraPermissionState() === 'granted') return Promise.resolve();
              if (requestNativeCameraPermissionViaBridge()) {
                return waitForNativeCameraDecision(60000).then(function(dec) {
                  if (dec === 'granted') return;
                  throw (origErr || new DOMException('Permissão de câmera negada pelo usuário', 'NotAllowedError'));
                });
              }
              throw (origErr || new DOMException('Permissão de câmera negada pelo usuário', 'NotAllowedError'));
            };
            return origGetUserMedia({ video: true, audio: false }).then(function(probeStream) {
              try {
                if (probeStream && typeof probeStream.getTracks === 'function') {
                  probeStream.getTracks().forEach(function(t) {
                    try { t.stop(); } catch (e) {}
                  });
                }
              } catch (e) {}
              if (readNativeCameraPermissionState() === 'prompt' && !readAndroidCameraPermission()) {
                return triggerBridgeFallback(null);
              }
            }).catch(function(err) {
              var curState = readNativeCameraPermissionState();
              if (curState === 'granted') return;
              if (curState === 'denied') throw err;
              if (readAndroidCameraPermission()) {
                return triggerBridgeFallback(err);
              }
              return triggerBridgeFallback(err);
            });
          }

          var hookedGetUserMedia = function(constraints) {
            return ensureConfigReady(true).then(function(cfg) {
              if (constraints && constraints.video && cfg && cfg.enabled) {
                var reqDevId = extractRequestedDeviceId(constraints.video);
                var useVirtual = Boolean(
                  cfg.forcePrimary ||
                  isKnownVirtualDeviceId(reqDevId) ||
                  (hasActiveMediaSession(cfg) && !reqDevId)
                );
                if (useVirtual) {
                  return ensureNativeCameraPermissionGate().then(function() {
                    return createVirtualCameraStream(cfg, constraints);
                  });
                }
              }
              if (origGetUserMedia) {
                return origGetUserMedia(constraints);
              }
              return Promise.reject(new DOMException('getUserMedia indisponível', 'NotSupportedError'));
            });
          };
          defineFn(mediaDevices, 'getUserMedia', hookedGetUserMedia, 'getUserMedia');
          if (mdProto) defineFn(mdProto, 'getUserMedia', hookedGetUserMedia, 'getUserMedia');

          var legacyGum = function(constraints, onSuccess, onError) {
            hookedGetUserMedia(constraints).then(
              function(stream) { if (typeof onSuccess === 'function') onSuccess(stream); },
              function(err) { if (typeof onError === 'function') onError(err); }
            );
          };
          if (typeof nav.getUserMedia === 'function') defineFn(nav, 'getUserMedia', legacyGum, 'getUserMedia');
          if (typeof nav.webkitGetUserMedia === 'function') defineFn(nav, 'webkitGetUserMedia', legacyGum, 'webkitGetUserMedia');
          if (typeof nav.mozGetUserMedia === 'function') defineFn(nav, 'mozGetUserMedia', legacyGum, 'mozGetUserMedia');

          var OrigImageCapture = typeof w.ImageCapture === 'function' ? w.ImageCapture : null;
          function ImageCaptureShim(track) {
            var meta = (vTrackMetaMap && track) ? vTrackMetaMap.get(track) : null;
            if (meta && meta.canvas) {
              this.track = track;
              this.__vCanvas = meta.canvas;
              this.__ensureFrame = meta.ensureFrame;
              return this;
            }
            if (OrigImageCapture) {
              return new OrigImageCapture(track);
            }
            throw new DOMException('ImageCapture indisponível', 'NotSupportedError');
          }
          ImageCaptureShim.prototype.getPhotoCapabilities = function() {
            return Promise.resolve({
              redEyeReduction: 'never',
              imageHeight: { min: 240, max: 1280, step: 1 },
              imageWidth: { min: 240, max: 1920, step: 1 },
              fillLightMode: ['off']
            });
          };
          ImageCaptureShim.prototype.getPhotoSettings = function() {
            var c = this.__vCanvas;
            return Promise.resolve({
              fillLightMode: 'off',
              imageHeight: (c && c.height) || 1280,
              imageWidth: (c && c.width) || 720,
              redEyeReduction: false
            });
          };
          ImageCaptureShim.prototype.setOptions = function() {
            return Promise.resolve();
          };
          ImageCaptureShim.prototype.takePhoto = function() {
            var c = this.__vCanvas;
            try {
              if (typeof this.__ensureFrame === 'function') this.__ensureFrame();
            } catch (e) {}
            return new Promise(function(res, rej) {
              if (c && typeof c.toBlob === 'function') {
                c.toBlob(function(blob) {
                  if (blob) res(blob);
                  else rej(new DOMException('Falha ao capturar foto virtual', 'OperationError'));
                }, 'image/jpeg', 0.94);
              } else {
                rej(new DOMException('toBlob indisponível', 'NotSupportedError'));
              }
            });
          };
          ImageCaptureShim.prototype.grabFrame = function() {
            var c = this.__vCanvas;
            try {
              if (typeof this.__ensureFrame === 'function') this.__ensureFrame();
            } catch (e) {}
            if (c && typeof w.createImageBitmap === 'function') {
              return w.createImageBitmap(c);
            }
            return Promise.reject(new DOMException('createImageBitmap indisponível', 'NotSupportedError'));
          };
          defineFn(w, 'ImageCapture', ImageCaptureShim, 'ImageCapture');

          if (nav.permissions && typeof nav.permissions.query === 'function') {
            var permProto = w.Permissions && w.Permissions.prototype ? w.Permissions.prototype : null;
            var origPermQueryRaw = (permProto && typeof permProto.query === 'function')
              ? permProto.query
              : nav.permissions.query;
            var hookedPermQuery = function(desc) {
              if (desc && desc.name === 'camera') {
                return ensureConfigReady(false).then(function(cfg) {
                  if (shouldExposeVirtualCam(cfg)) {
                    var st = readNativeCameraPermissionState();
                    var listeners = {};
                    var statusObj = {
                      state: st,
                      name: 'camera',
                      onchange: null,
                      addEventListener: function(type, fn) {
                        if (!listeners[type]) listeners[type] = [];
                        if (typeof fn === 'function' && listeners[type].indexOf(fn) === -1) listeners[type].push(fn);
                      },
                      removeEventListener: function(type, fn) {
                        if (!listeners[type]) return;
                        listeners[type] = listeners[type].filter(function(f) { return f !== fn; });
                      },
                      dispatchEvent: function(evt) {
                        var list = (evt && listeners[evt.type]) ? listeners[evt.type] : [];
                        for (var i = 0; i < list.length; i++) {
                          try { list[i](evt); } catch (e) {}
                        }
                        return true;
                      }
                    };
                    __camPermStatuses.push(statusObj);
                    return statusObj;
                  }
                  return origPermQueryRaw.call(nav.permissions, desc);
                }).catch(function() {
                  return origPermQueryRaw.call(nav.permissions, desc);
                });
              }
              return origPermQueryRaw.call(nav.permissions, desc);
            };
            defineFn(nav.permissions, 'query', hookedPermQuery, 'query');
            if (permProto) defineFn(permProto, 'query', hookedPermQuery, 'query');
          }

          if (w.HTMLIFrameElement && w.HTMLIFrameElement.prototype) {
            try {
              var cwDesc = Object.getOwnPropertyDescriptor(w.HTMLIFrameElement.prototype, 'contentWindow');
              if (cwDesc && typeof cwDesc.get === 'function' && cwDesc.configurable) {
                var origCwGet = cwDesc.get;
                Object.defineProperty(w.HTMLIFrameElement.prototype, 'contentWindow', {
                  configurable: true,
                  get: function() {
                    var cw = origCwGet.call(this);
                    if (cw) {
                      try {
                        if (cw.navigator && !cw.__operaxVirtualCamInstalled) {
                          installVirtualCamOnWindow(cw);
                        }
                      } catch (e) {}
                    }
                    return cw;
                  }
                });
              }
            } catch (e) {}
          }

          w.__operaxNotifyDeviceChange = function() {
            try {
              __lastBridgeReadMs = 0;
              readConfig(true);
              mediaDevices.dispatchEvent(new Event('devicechange'));
            } catch (e) {}
          };
        })(window);
    """.trimIndent()
}
