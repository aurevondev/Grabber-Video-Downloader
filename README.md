# Grabber — Video Downloader (Android APK + yt-dlp Backend)

YouTube, Instagram, TikTok ve Pinterest'ten video indiren mobil uygulama.
Capacitor 6 + native Android Java köprüsü ile yazıldı.

## İki parçalı yapı

```
┌────────────────────┐         ┌─────────────────────┐
│   Android APK      │  HTTPS  │  yt-dlp Backend     │
│   (WebView + Java) │ ──────► │  (Python / Flask)   │
│   Capacitor 6      │         │  Railway/Render/Fly │
└────────────────────┘         └─────────────────────┘
   Telefonda çalışır              Bulutta çalışır
   Link yapıştırır               Video URL'sini çözer
   Galeriye kaydeder             1080p, 4K vs. formatlar
```

**Backend olmadan:**
- ✅ Instagram, TikTok, Pinterest → iyi çalışır
- ⚠️ YouTube → çoğu video indirilemez (YouTube artık auth istiyor)

**Backend ile:**
- ✅ Hepsi mükemmel — YouTube dahil 4K'ya kadar

---

## 🚀 Backend'i 5 dakikada yayınla

### Seçenek A: Railway (önerilen, en kolay)

1. GitHub'da repo oluştur, bu klasörü pushla
2. https://railway.app/new → "Deploy from GitHub repo"
3. Railway otomatik Dockerfile'ı bulur
4. **Variables** sekmesi → `GRABBER_API_KEY` ekle (random bir şey, `openssl rand -hex 32`)
5. **Deploy** → birkaç dakika bekle
6. URL'ni kopyala (örn. `https://grabber-backend-production.up.railway.app`)
7. Uygulamayı aç → Ayarlar → Backend URL'e yapıştır → Kaydet & Test Et ✅

### Seçenek B: Render

1. https://render.com → New + → Blueprint
2. `render.yaml` dosyasını göster → otomatik deploy
3. GRABBER_API_KEY otomatik üretilir

### Seçenek C: Fly.io

```bash
cd backend
fly launch          # fly.toml'u okur
fly secrets set GRABBER_API_KEY=$(openssl rand -hex 32)
fly deploy
```

### Seçenek D: Docker (kendi sunucun)

```bash
cd backend
cp .env.example .env
# .env dosyasında GRABBER_API_KEY'i düzenle
docker-compose up -d
```

### Backend'i test et

```bash
curl https://your-backend-url/health
# {"ok":true,"ts":1700000000,"yt_dlp":true}

curl -X POST https://your-backend-url/info \
  -H "Authorization: Bearer YOUR_KEY" \
  -H "Content-Type: application/json" \
  -d '{"url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}'
# {"platform":"yt","title":"...","formats":[...]}
```

---

## 📱 Android APK üret

### Hazırlık (kendi makinende)
- Node.js 18+
- Java JDK 17
- Android SDK 34 (Android Studio ile en kolayı)
- ANDROID_HOME ayarlı

### Build
```bash
cd video-downloader
chmod +x scripts/build-apk.sh
bash scripts/build-apk.sh
```

APK çıktısı: `android/app/build/outputs/apk/debug/app-debug.apk`

### Telefona yükle
```bash
adb install android/app/build/outputs/apk/debug/app-debug.apk
```

ya da APK'yı telefona at, "Bilinmeyen kaynaklar"ı aç, elle yükle.

---

## ⚙️ Uygulama içinde backend ayarı

1. Uygulamayı aç
2. Alt menüden **ℹ️ Hakkında** sekmesine geç
3. **Backend URL** alanına Railway/Render/Fly URL'ni yapıştır
4. (İsteğe bağlı) **API anahtarı** alanına `GRABBER_API_KEY`'i yapıştır
5. **💾 Kaydet & Test Et** → ✅ yeşil görünmeli

Artık YouTube dahil tüm platformlardan 4K'ya kadar indirebilirsin.

---

## 📂 Proje yapısı

```
video-downloader/
├── www/                  # Web UI
│   ├── index.html
│   ├── css/app.css
│   └── js/
│       ├── app.js         # Frontend logic
│       └── native-shim.js # Web fallback shim
├── android/              # Native Android
│   ├── MainActivity.java # WebView + JS bridge
│   ├── GrabberBridge.java# Video extraction + DownloadManager
│   └── ...
├── backend/              # yt-dlp Flask backend
│   ├── app.py
│   ├── Dockerfile
│   ├── docker-compose.yml
│   ├── railway.toml
│   ├── render.yaml
│   ├── fly.toml
│   └── requirements.txt
├── scripts/build-apk.sh
└── README.md
```

---

## 🔒 Güvenlik notları

- **Üretimde mutlaka `GRABBER_API_KEY` ayarla** — aksi halde herkes senin sunucunu kullanıp bandwidth'ini yer.
- CORS açık (`flask-cors`) — sadece senin uygulamanın kullanacağı için sorun değil.
- Video URL'leri kısa süreliğine geçerlidir (YouTube özellikle), sürekli backend'den çekmek gerekir.
- `MAX_DURATION_SEC` env ile uzun video limitini ayarla.

---

## ⚖️ Yasal uyarı

Bu uygulama **yalnızca özgürce paylaşılan veya telif hakkı sana ait içerikleri** indirmek için tasarlandı. İndirilen içeriklerin telif hakkı sorumluluğu tamamen kullanıcıya aittir.

Uygulama YouTube, Instagram, TikTok, Pinterest ile bağlantılı değildir.
Google Play'e yüklenemez (ToS ihlali), sadece yan yükleme ile çalışır.
