# Kick Bildirim (Android)

`https://kick.com/revanch` (veya istediğiniz herhangi bir Kick kanalı) canlı sohbetinde belirlediğiniz isim/kelimeler geçtiğinde Android telefonunuza anlık sesli/titreşimli bildirim gönderen Kotlin uygulaması.

## Öne Çıkan Özellikler
- **Güncel Kick Protokolü (Ekim 2026+):** Kick'in Pusher'dan geçtiği **Centrifugo** WebSocket altyapısını (`web.kick.com/api/v1/realtime/connection` + anonim guest token yenileme + ping/pong) destekler; gerekirse Pusher yedeğine düşer.
- **Arka Plan Çalışması:** Android Foreground Service (`specialUse`) sayesinde ekran kapalıyken bile sohbeti izlemeye devam eder.
- **Türkçe Uyumlu Eşleşme:** `ı/I`, `i/İ` farklarını gözetir; `@isim` şeklinde etiketlemeleri ve tam kelime sınırlarını doğru yakalar.
- **Çoklu Anahtar Kelime & Bekleme Süresi:** Virgülle birden fazla isim/nick ekleyebilir, kendi yazdığınız mesajları hariç tutabilir ve bildirim aralığı (cooldown) koyabilirsiniz.
- **Emote Temizliği & Geçmiş:** `[emote:123:KEKW]` ifadelerini `:KEKW:` olarak gösterir, yakalanan son 60 mesajı uygulama içinde saklar. Mesaja dokunduğunuzda Kick kanalını açar.

## APK Oluşturma (2 Yöntem)

### Yöntem 1: Android Studio (Bilgisayarda)
1. Bu ZIP arşivini bir klasöre çıkartın.
2. **Android Studio**'yu açıp **Open** seçeneğiyle `KickMentionNotifier` klasörünü seçin.
3. Gradle senkronizasyonu tamamlandıktan sonra **Build > Build Bundle(s) / APK(s) > Build APK(s)** menüsüne tıklayın.
4. Oluşan `app/build/outputs/apk/debug/app-debug.apk` dosyasını telefonunuza atıp kurun.

### Yöntem 2: GitHub Actions (Bilgisayara kurmadan)
1. Bu klasörü GitHub'da yeni bir depoya yükleyin (`.github/workflows/build-apk.yml` dahil!).
2. GitHub'daki **Actions** sekmesinden **Build Android Debug APK** iş akışının bitmesini bekleyin.
3. Çıkan **KickMentionNotifier-debug-apk** dosyasını indirip telefonunuza kurun.

## Önemli İpuçları
- **Cloudflare 403 Hatası Alırsanız:** Kick'in kanal API'si (`https://kick.com/api/v2/channels/revanch`) bazen mobil ağlarda Cloudflare doğrulamasına takılabilir. Böyle bir durumda tarayıcınızda `https://kick.com/api/v2/channels/revanch` adresini açın, JSON içindeki `"chatroom": {"id": 123456}` sayısını kopyalayıp uygulamadaki **Chatroom ID** alanına yapıştırın. WebSocket bağlantısı doğrudan bu ID ile açılacaktır.
- **Arka Planda Kapanmaması İçin:** Uygulama içindeki **Pil Ayarı** düğmesinden *Kick Bildirim* uygulaması için pil optimizasyonunu kapatın (Kısıtlanmamış seçin).
