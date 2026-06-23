/* Grabber — client-side video fetcher + native bridge */
(() => {
  'use strict';

  const $ = id => document.getElementById(id);

  // Platform detector
  const PLATFORMS = [
    { id: 'yt',  name: 'YouTube',   match: /(?:youtube\.com|youtu\.be)/i,  emoji: '▶', label: 'YouTube' },
    { id: 'ig',  name: 'Instagram', match: /(?:instagram\.com|instagr\.am)/i, emoji: '📷', label: 'Instagram' },
    { id: 'tt',  name: 'TikTok',    match: /(?:tiktok\.com|vm\.tiktok\.com)/i, emoji: '🎵', label: 'TikTok' },
    { id: 'pin', name: 'Pinterest', match: /(?:pinterest\.com|pin\.it)/i, emoji: '📌', label: 'Pinterest' }
  ];

  function detectPlatform(url) {
    if (!url) return null;
    for (const p of PLATFORMS) {
      if (p.match.test(url)) return p;
    }
    return null;
  }

  // History (localStorage)
  const HISTORY_KEY = 'grabber_history';
  function loadHistory() {
    try { return JSON.parse(localStorage.getItem(HISTORY_KEY) || '[]'); } catch(e){ return []; }
  }
  function saveHistory(arr) {
    try { localStorage.setItem(HISTORY_KEY, JSON.stringify(arr.slice(0, 30))); } catch(e){}
  }
  function addToHistory(item) {
    const arr = loadHistory();
    arr.unshift(Object.assign({ ts: Date.now() }, item));
    saveHistory(arr);
    renderHistory();
  }
  function renderHistory() {
    const list = $('historyList');
    const arr = loadHistory();
    if (!arr.length) {
      list.innerHTML = '<li class="empty">Henüz indirme yok. Link yapıştırıp başla.</li>';
      return;
    }
    list.innerHTML = arr.map((h, i) => {
      const icon = h.thumb
        ? `<img src="${h.thumb}" alt="">`
        : (PLATFORMS.find(p=>p.id===h.platform)?.emoji || '🎬');
      return `<li class="history-item" data-i="${i}">
        <div class="history-thumb">${icon}</div>
        <div class="history-info">
          <h4>${escapeHtml(h.title || 'Video')}</h4>
          <p>${escapeHtml(h.platformLabel || '')} · ${timeAgo(h.ts)}</p>
        </div>
      </li>`;
    }).join('');
    list.querySelectorAll('.history-item').forEach(el => {
      el.addEventListener('click', () => {
        const item = loadHistory()[parseInt(el.dataset.i)];
        if (item && item.url) {
          $('urlInput').value = item.url;
          handleFetch();
        }
      });
    });
  }

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  }
  function timeAgo(ts) {
    const s = Math.floor((Date.now() - ts) / 1000);
    if (s < 60) return s + 's önce';
    if (s < 3600) return Math.floor(s/60) + 'dk önce';
    if (s < 86400) return Math.floor(s/3600) + 'sa önce';
    return Math.floor(s/86400) + 'g önce';
  }
  function humanSize(b) {
    if (!b) return '';
    if (b < 1024) return b + ' B';
    if (b < 1024*1024) return (b/1024).toFixed(1) + ' KB';
    if (b < 1024*1024*1024) return (b/1024/1024).toFixed(1) + ' MB';
    return (b/1024/1024/1024).toFixed(2) + ' GB';
  }

  // ===== Fetch video info =====
  // On Android (Capacitor), delegate to native via window.Grabber.bridge.fetch(url).
  // On web, we first try user-configured backend (if set), then fall back to oEmbed.
  async function fetchVideo(url) {
    const backend = localStorage.getItem('grabber_backend_url');
    const key     = localStorage.getItem('grabber_backend_key');

    // If running natively, defer to native bridge (which itself may use backend)
    if (window.Grabber && window.Grabber.native) {
      return await window.Grabber.bridge.fetch(url);
    }

    // Web + backend configured: try backend first
    if (backend) {
      try {
        const headers = { 'Content-Type': 'application/json' };
        if (key) { headers['Authorization'] = 'Bearer ' + key; headers['X-Api-Key'] = key; }
        const r = await fetch(backend.replace(/\/$/, '') + '/info', {
          method: 'POST',
          headers,
          body: JSON.stringify({ url })
        });
        if (r.ok) {
          const j = await r.json();
          if (!j.error) {
            return {
              platform: j.platform || 'other',
              platformLabel: j.platform === 'yt' ? 'YouTube' : j.platform === 'ig' ? 'Instagram' : j.platform === 'tt' ? 'TikTok' : j.platform === 'pin' ? 'Pinterest' : 'Video',
              title: j.title || 'Video',
              author: j.author || '',
              thumb: j.thumb || '',
              duration: j.duration || 0,
              url,
              directUrls: j.direct_urls || [],
              qualities: (j.formats || []).slice(0, 10).map(f => ({
                id: f.format_id,
                label: f.height ? (f.height >= 720 ? f.height + 'p' : f.height + 'p') : (f.ext || 'mp4').toUpperCase(),
                size: f.size_human || '',
                note: f.note || ''
              }))
            };
          }
        }
      } catch (e) { console.warn('web backend failed', e); }
    }

    // Web fallback (best-effort oEmbed)
    return await fetchWeb(url);
  }

  async function fetchWeb(url) {
    const plat = detectPlatform(url);
    if (!plat) throw new Error('Desteklenmeyen platform');

    // Use oEmbed for basic metadata (no API key)
    try {
      if (plat.id === 'yt') {
        // YouTube oEmbed
        const videoId = extractYouTubeId(url);
        if (!videoId) throw new Error('Geçersiz YouTube linki');
        const r = await fetch(`https://www.youtube.com/oembed?url=${encodeURIComponent(url)}&format=json`);
        const j = await r.json();
        return {
          platform: 'yt', platformLabel: 'YouTube',
          title: j.title || 'YouTube video',
          author: j.author_name || '',
          thumb: j.thumbnail_url || `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`,
          duration: '',
          url, videoId,
          qualities: [
            { id: 'mp4-720', label: 'MP4 · 720p', size: '', note: 'Yerel indirme için Android uygulamasını kullan' }
          ]
        };
      }
      if (plat.id === 'tt') {
        // Try to resolve the canonical page
        return {
          platform: 'tt', platformLabel: 'TikTok',
          title: 'TikTok videosu',
          author: '',
          thumb: '',
          duration: '',
          url,
          qualities: [
            { id: 'tt-nowm', label: 'Filigransız', size: '', note: 'Android için en iyi sonuç' }
          ]
        };
      }
      if (plat.id === 'ig') {
        return {
          platform: 'ig', platformLabel: 'Instagram',
          title: 'Instagram gönderisi',
          author: '', thumb: '', duration: '', url,
          qualities: [
            { id: 'ig-mp4', label: 'MP4', size: '', note: 'Android için en iyi sonuç' }
          ]
        };
      }
      if (plat.id === 'pin') {
        return {
          platform: 'pin', platformLabel: 'Pinterest',
          title: 'Pinterest videosu',
          author: '', thumb: '', duration: '', url,
          qualities: [
            { id: 'pin-mp4', label: 'MP4', size: '', note: 'Android için en iyi sonuç' }
          ]
        };
      }
    } catch(e) {
      console.warn('oEmbed failed', e);
    }
    return {
      platform: plat.id, platformLabel: plat.label,
      title: 'Video', author: '', thumb: '', duration: '', url,
      qualities: [{ id: 'default', label: 'İndir', size: '', note: '' }]
    };
  }

  function extractYouTubeId(url) {
    const m = url.match(/(?:v=|youtu\.be\/|embed\/|shorts\/)([\w-]{11})/);
    return m ? m[1] : null;
  }

  // ===== Render detected platform + card =====
  function renderDetected(url) {
    const plat = detectPlatform(url);
    const out = $('detectedPlatform');
    if (!plat) {
      out.innerHTML = url ? '⚠️ Desteklenmeyen link' : '';
      return null;
    }
    out.innerHTML = `<span class="badge ${plat.id}">${plat.emoji} ${plat.label}</span> Link tanındı`;
    return plat;
  }

  function renderFetchCard(info) {
    $('fetchCard').classList.remove('hidden');
    $('videoTitle').textContent = info.title || 'Video';
    $('videoAuthor').textContent = info.author || info.platformLabel;
    $('videoDuration').textContent = info.duration || '';
    const img = $('thumb');
    if (info.thumb) { img.src = info.thumb; img.style.display = ''; }
    else { img.src = ''; img.style.display = 'none'; }
    $('badge').textContent = info.platformLabel;

    const qList = $('qualityList');
    qList.innerHTML = '';
    info.qualities.forEach((q, i) => {
      const el = document.createElement('div');
      el.className = 'quality' + (i === 0 ? ' active' : '');
      el.innerHTML = `
        <div>
          <div class="qname">${escapeHtml(q.label)}</div>
          <div class="qmeta">${escapeHtml(q.note || '')}</div>
        </div>
        <div class="qsize">${escapeHtml(q.size || '')}</div>
      `;
      el.addEventListener('click', () => {
        qList.querySelectorAll('.quality').forEach(x => x.classList.remove('active'));
        el.classList.add('active');
      });
      qList.appendChild(el);
    });

    $('result').classList.add('hidden');
    $('progressWrap').classList.add('hidden');
    $('fetchCard').dataset.info = JSON.stringify(info);
  }

  function getSelectedQuality() {
    const active = document.querySelector('.quality.active');
    if (!active) return null;
    return active.querySelector('.qname').textContent;
  }

  // ===== Download =====
  async function startDownload() {
    const info = JSON.parse($('fetchCard').dataset.info || '{}');
    if (!info.url) return;

    const btn = $('downloadBtn');
    btn.disabled = true;
    btn.textContent = '⏳ Hazırlanıyor…';
    $('result').classList.add('hidden');
    $('progressWrap').classList.remove('hidden');
    setProgress(0, 'Başlatılıyor…');

    try {
      let res;
      if (window.Grabber && window.Grabber.native) {
        res = await window.Grabber.bridge.download({
          url: info.url,
          platform: info.platform,
          title: info.title,
          quality: getSelectedQuality() || 'best',
          direct_urls: info.directUrls || []
        }, evt => {
          if (evt.type === 'progress') setProgress(evt.percent, evt.text);
          else if (evt.type === 'log') setProgress(null, evt.text);
        });
      } else {
        // Web fallback: open direct URL in new tab if available, otherwise the source page
        res = await webFallbackDownload(info);
      }

      setProgress(100, 'Tamamlandı');
      $('result').classList.remove('hidden');
      $('result').classList.remove('err');
      $('result').innerHTML = `✅ ${res.message || 'İndirildi'}<br><span style="font-size:12px;opacity:.8">${escapeHtml(res.path || res.location || '')}</span>`;
      addToHistory({
        url: info.url, platform: info.platform, platformLabel: info.platformLabel,
        title: info.title, thumb: info.thumb
      });
      renderFilesPage();
    } catch (e) {
      console.error(e);
      $('result').classList.remove('hidden');
      $('result').classList.add('err');
      $('result').textContent = '❌ ' + (e.message || 'İndirme başarısız');
    } finally {
      btn.disabled = false;
      btn.textContent = '⬇ İndir';
    }
  }

  async function webFallbackDownload(info) {
    setProgress(50, 'İndiriliyor…');
    const url = (info.directUrls && info.directUrls[0]) || info.url;
    try {
      const a = document.createElement('a');
      a.href = url; a.download = (info.title || 'video') + '.mp4';
      a.target = '_blank'; a.rel = 'noopener';
      document.body.appendChild(a);
      a.click();
      a.remove();
    } catch(e) {}
    return { message: 'İndirme başlatıldı', path: url };
  }

  function setProgress(pct, text) {
    const f = $('progressFill');
    const t = $('progressText');
    const p = $('progressPercent');
    if (pct === null) { t.textContent = text; return; }
    f.style.width = pct + '%';
    t.textContent = text;
    p.textContent = Math.floor(pct) + '%';
  }

  // ===== Tabs =====
  function switchTab(tab) {
    document.querySelectorAll('.tab').forEach(t => t.classList.toggle('active', t.dataset.tab === tab));
    document.getElementById('pageFiles').classList.toggle('hidden', tab !== 'files');
    document.getElementById('pageAbout').classList.toggle('hidden', tab !== 'about');
    document.querySelector('main').style.display = (tab === 'home') ? '' : 'none';
    document.querySelector('header.hero').style.display = (tab === 'home') ? '' : 'none';
    if (tab === 'files') renderFilesPage();
  }

  function renderFilesPage() {
    const files = JSON.parse(localStorage.getItem('grabber_files') || '[]');
    const list = $('filesList');
    if (!files.length) {
      list.innerHTML = '<div class="empty">Henüz dosya yok. Ana sayfadan indir.</div>';
      return;
    }
    list.innerHTML = files.map((f, i) => `
      <div class="file-item">
        <div class="file-icon">🎬</div>
        <div class="file-info">
          <h4>${escapeHtml(f.title)}</h4>
          <p>${escapeHtml(f.platformLabel)} · ${humanSize(f.size)}</p>
        </div>
        <button class="file-action" data-act="share" data-i="${i}">↗</button>
        <button class="file-action" data-act="delete" data-i="${i}">🗑</button>
      </div>
    `).join('');
    list.querySelectorAll('button').forEach(btn => {
      btn.addEventListener('click', () => {
        const i = parseInt(btn.dataset.i);
        const arr = JSON.parse(localStorage.getItem('grabber_files') || '[]');
        const f = arr[i];
        if (btn.dataset.act === 'share' && f.path && window.Grabber?.bridge?.share) {
          window.Grabber.bridge.share(f.path);
        }
        if (btn.dataset.act === 'delete') {
          if (window.Grabber?.bridge?.deleteFile) window.Grabber.bridge.deleteFile(f.path);
          arr.splice(i, 1);
          localStorage.setItem('grabber_files', JSON.stringify(arr));
          renderFilesPage();
        }
      });
    });
  }

  // ===== Wire up =====
  let fetchTimer = null;
  function handleFetch() {
    const url = $('urlInput').value.trim();
    const plat = renderDetected(url);
    if (!plat || !url) return;
    clearTimeout(fetchTimer);
    fetchTimer = setTimeout(async () => {
      try {
        $('downloadBtn').disabled = true;
        const info = await fetchVideo(url);
        renderFetchCard(info);
      } catch (e) {
        $('detectedPlatform').innerHTML = `<span style="color:#ff8a8a">⚠️ ${escapeHtml(e.message || 'Hata')}</span>`;
      } finally {
        $('downloadBtn').disabled = false;
      }
    }, 400);
  }

  $('urlInput').addEventListener('input', handleFetch);
  $('urlInput').addEventListener('paste', () => setTimeout(handleFetch, 50));

  $('pasteBtn').addEventListener('click', async () => {
    try {
      const text = await navigator.clipboard.readText();
      $('urlInput').value = text;
      handleFetch();
    } catch(e) { showToast('Panoya erişilemedi'); }
  });

  $('clearBtn').addEventListener('click', () => {
    $('urlInput').value = '';
    $('detectedPlatform').innerHTML = '';
    $('fetchCard').classList.add('hidden');
  });

  $('downloadBtn').addEventListener('click', startDownload);

  $('shareBtn').addEventListener('click', () => {
    const url = $('urlInput').value.trim();
    if (window.Grabber?.bridge?.shareUrl) window.Grabber.bridge.shareUrl(url);
    else if (navigator.share) navigator.share({ url });
    else showToast('Paylaşım desteklenmiyor');
  });

  $('clearHistory').addEventListener('click', () => {
    if (confirm('Geçmişi temizle?')) {
      localStorage.removeItem('grabber_history');
      renderHistory();
    }
  });

  document.querySelectorAll('.tab').forEach(t => {
    t.addEventListener('click', () => switchTab(t.dataset.tab));
  });

  // ===== Backend settings =====
  function loadBackendSettings() {
    const url = localStorage.getItem('grabber_backend_url') || '';
    const key = localStorage.getItem('grabber_backend_key') || '';
    $('backendUrl').value = url;
    $('backendKey').value = key;
  }
  async function saveBackendSettings() {
    const url = $('backendUrl').value.trim();
    const key = $('backendKey').value.trim();
    localStorage.setItem('grabber_backend_url', url);
    localStorage.setItem('grabber_backend_key', key);
    // Push to native if available
    if (window.Grabber?.native && window.Grabber.bridge.setBackend) {
      try { await window.Grabber.bridge.setBackend({ url, key }); } catch(e){}
    }
    // Test the backend
    const status = $('backendStatus');
    status.innerHTML = '🔄 Test ediliyor…';
    status.style.color = 'var(--muted)';
    if (!url) {
      status.innerHTML = '⚠️ Backend URL boş. Sadece yerleşik scraping kullanılacak.';
      status.style.color = 'var(--warn, #fbbf24)';
      return;
    }
    try {
      const r = await fetch(url.replace(/\/$/, '') + '/health', {
        headers: key ? { 'Authorization': 'Bearer ' + key, 'X-Api-Key': key } : {}
      });
      const j = await r.json();
      if (j.ok) {
        status.innerHTML = `✅ Bağlantı başarılı! yt-dlp: ${j.yt_dlp ? 'mevcut ✓' : 'YOK ✗'}`;
        status.style.color = 'var(--success, #34d399)';
      } else {
        status.innerHTML = '❌ Beklenmeyen yanıt';
        status.style.color = '#ff8a8a';
      }
    } catch (e) {
      status.innerHTML = '❌ Bağlanılamadı: ' + e.message;
      status.style.color = '#ff8a8a';
    }
  }
  $('saveBackend').addEventListener('click', saveBackendSettings);
  loadBackendSettings();

  function showToast(msg) {
    const t = document.createElement('div');
    t.textContent = msg;
    t.style.cssText = 'position:fixed;top:80px;left:50%;transform:translateX(-50%);background:rgba(0,0,0,.85);color:#fff;padding:8px 16px;border-radius:999px;font-size:13px;z-index:999';
    document.body.appendChild(t);
    setTimeout(() => t.remove(), 1800);
  }

  // Boot
  renderHistory();
  renderFilesPage();

  // Detect native bridge
  if (window.Grabber?.native) {
    console.log('Grabber running in native mode');
    document.body.classList.add('native');
  }
})();
