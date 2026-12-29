package com.operax.browser.lab

/**
 * Self-contained HTML/JS Compatibility Lab executed inside OPeRaX WebView
 * to validate MediaDevices, getUserMedia, MediaStream, RTCPeerConnection, Permissions,
 * and OPeRaXMediaBridge state without relying on unknown external websites.
 */
object MediaApiTestSuite {
    fun buildCompatibilityLabHtml(): String = """
        <!doctype html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width, initial-scale=1.0" />
          <title>OPeRaX Compatibility Lab</title>
          <style>
            body { background:#07080B; color:#F1F5F9; font-family: sans-serif; padding:16px; margin:0; }
            .card { background:#0F1117; border:1px solid rgba(255,255,255,0.1); border-radius:8px; padding:12px; margin-bottom:12px; }
            button { background:#8B5CF6; color:#fff; border:none; border-radius:6px; padding:10px 14px; font-weight:600; width:100%; margin-top:6px; }
            pre { font-family: monospace; font-size:12px; color:#94A3B8; white-space:pre-wrap; }
            video { width:100%; max-height:320px; object-fit:cover; background:#000; border-radius:6px; margin-top:8px; }
          </style>
        </head>
        <body>
          <div class="card">
            <h3>OPeRaX WebView Media API Lab</h3>
            <button onclick="runLab()">Executar Bateria de Testes</button>
          </div>
          <div class="card">
            <video id="preview" autoplay muted playsinline></video>
            <pre id="output">Aguardando execução...</pre>
          </div>
          <script>
            async function runLab() {
              const out = [];
              out.push('navigator.mediaDevices: ' + (!!navigator.mediaDevices));
              out.push('RTCPeerConnection: ' + (typeof RTCPeerConnection !== 'undefined'));

              if (window.OPeRaXMediaBridge) {
                out.push('Dark Bridge State: ' + window.OPeRaXMediaBridge.getBridgeState());
                const sources = JSON.parse(window.OPeRaXMediaBridge.getAuthorizedSourcesJson() || '[]');
                out.push('DARK HUB Fontes Autorizadas: ' + sources.length);
                if (window.OPeRaXMediaBridge.getVirtualCameraConfigJson) {
                  const vc = JSON.parse(window.OPeRaXMediaBridge.getVirtualCameraConfigJson() || '{}');
                  const modeTag = vc.forcePrimary ? 'PRIMÁRIA FORÇADA' : 'SECUNDÁRIA';
                  const srcTag = vc.hasSession ? vc.sourceName : 'Standby';
                  out.push('VirtualCam: ' + (vc.enabled ? (modeTag + ' (' + srcTag + ')') : 'DESATIVADA'));
                  out.push('MediaProjectionService: ' + (vc.projectionServiceRunning ? ('ATIVO (' + vc.projectionMode + ' · ' + vc.projectionFramesInjected + ' frames)') : 'INATIVO'));
                }
              }

              try {
                const devs = await navigator.mediaDevices.enumerateDevices();
                const cams = devs.filter(function(d) { return d.kind === 'videoinput'; });
                out.push('enumerateDevices: ' + devs.length + ' total (' + cams.length + ' câmeras)');
                cams.forEach(function(c, i) {
                  out.push('  [' + (i + 1) + '] ' + (c.label || c.deviceId));
                });
              } catch (e) {
                out.push('enumerateDevices ERR: ' + e.message);
              }

              try {
                const stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
                document.getElementById('preview').srcObject = stream;
                const track = stream.getVideoTracks()[0];
                const s = track.getSettings();
                out.push('getUserMedia OK [' + track.label + ']: ' + s.width + 'x' + s.height + ' @ ' + s.frameRate + 'fps');
              } catch (e) {
                out.push('getUserMedia ERR: ' + e.name + ' - ' + e.message);
              }

              try {
                const pc1 = new RTCPeerConnection();
                const pc2 = new RTCPeerConnection();
                pc1.createDataChannel('operax-probe');
                const offer = await pc1.createOffer();
                await pc1.setLocalDescription(offer);
                await pc2.setRemoteDescription(offer);
                const answer = await pc2.createAnswer();
                await pc2.setLocalDescription(answer);
                await pc1.setRemoteDescription(answer);
                out.push('WebRTC SDP Loopback: OK (' + pc1.signalingState + ')');
                pc1.close();
                pc2.close();
              } catch (e) {
                out.push('WebRTC ERR: ' + e.message);
              }

              document.getElementById('output').textContent = out.join('\n');
            }
          </script>
        </body>
        </html>
    """.trimIndent()
}
