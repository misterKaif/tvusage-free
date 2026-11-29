package com.tvusage.free.bot;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.tvusage.free.util.AppPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class TelegramWorker {
    private final Context context;
    private final AppPreferences prefs;
    private final OkHttpClient client;
    private final Handler mainHandler;
    private boolean isRunning = false;
    private long lastUpdateId = 0;

    public TelegramWorker(Context context) {
        this.context = context;
        this.prefs = new AppPreferences(context);
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.client = new OkHttpClient.Builder()
                .readTimeout(60, TimeUnit.SECONDS)
                .build();
    }

    public void startPolling() {
        isRunning = true;
        new Thread(this::pollLoop).start();
    }

    public void stopPolling() {
        isRunning = false;
    }

    private void pollLoop() {
        while (isRunning) {
            String token = prefs.getTgBotToken();
            if (token == null || token.isEmpty()) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException ignored) {}
                continue;
            }

            try {
                String url = "https://api.telegram.org/bot" + token + "/getUpdates?offset=" + (lastUpdateId + 1) + "&timeout=25";
                Request req = new Request.Builder().url(url).build();
                Response resp = client.newCall(req).execute();
                if (resp.isSuccessful() && resp.body() != null) {
                    String body = resp.body().string();
                    JSONObject json = new JSONObject(body);
                    if (json.optBoolean("ok")) {
                        JSONArray results = json.optJSONArray("result");
                        if (results != null) {
                            for (int i = 0; i < results.length(); i++) {
                                JSONObject update = results.getJSONObject(i);
                                lastUpdateId = update.optLong("update_id");
                                handleTelegramUpdate(update);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException ignored) {}
            }
        }
    }

    private boolean isAdmin(String chatId) {
        String configured = prefs.getTgChatId().trim();
        if (configured.isEmpty()) {
            // First user to message the bot becomes admin automatically
            prefs.setTgChatId(chatId);
            return true;
        }

        String[] ids = configured.split(",");
        for (String id : ids) {
            if (id.trim().equals(chatId)) {
                return true;
            }
        }
        return false;
    }

    private void handleTelegramUpdate(JSONObject update) {
        // 1. Check callback query (inline buttons)
        if (update.has("callback_query")) {
            JSONObject cb = update.optJSONObject("callback_query");
            if (cb != null) {
                String data = cb.optString("data");
                JSONObject from = cb.optJSONObject("from");
                String senderId = from != null ? String.valueOf(from.optLong("id")) : "";

                if (isAdmin(senderId)) {
                    if (data.startsWith("grant_")) {
                        int minutes = Integer.parseInt(data.replace("grant_", ""));
                        prefs.addGrantMinutes(minutes);
                        broadcastTimeChanged("Родители добавили +" + minutes + " мин!");
                        sendMessageWithMenu(senderId, "✅ Выдано +" + minutes + " мин просмотра!\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
                    } else if (data.startsWith("take_")) {
                        int minutes = Integer.parseInt(data.replace("take_", ""));
                        prefs.deductMinutes(minutes);
                        broadcastTimeChanged("Родители уменьшили время на " + minutes + " мин.");
                        sendMessageWithMenu(senderId, "🔻 Убавлено -" + minutes + " мин просмотра.\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
                    } else if ("reject".equals(data)) {
                        sendMessageWithMenu(senderId, "❌ Запрос на добавление времени отклонен.");
                    } else if ("reset_pin".equals(data)) {
                        prefs.resetParentPinToDefault();
                        broadcastTimeChanged("Пароль сброшен родителями на стандартный!");
                        sendMessageWithMenu(senderId, "🔑 *Пароль сброшен!*\nНовый пароль: `⬆️ ⬆️ ⬇️ ⬇️` (`UP,UP,DOWN,DOWN`)\nТаймаут ожидания снят.");
                    } else if ("sleep_tv".equals(data)) {
                        com.tvusage.free.util.TvControlHelper.sleepTv(context);
                        sendMessageWithMenu(senderId, "🌙 *Телевизор переведен в спящий режим (Standby).*");
                    }
                }
            }
            return;
        }

        // 2. Check regular text messages
        if (update.has("message")) {
            JSONObject msg = update.optJSONObject("message");
            if (msg == null) return;
            JSONObject chat = msg.optJSONObject("chat");
            String chatId = chat != null ? String.valueOf(chat.optLong("id")) : "";
            JSONObject from = msg.optJSONObject("from");
            String fromName = from != null ? (from.optString("first_name") + " " + from.optString("last_name")).trim() : "";
            String username = from != null ? from.optString("username") : "";
            String text = msg.optString("text").trim();

            // Record this Telegram user so admin web UI can show them
            prefs.recordTgUser(chatId, fromName, username);

            if (!isAdmin(chatId)) {
                sendMessageWithMenu(chatId, "⚠️ Ваш Telegram Chat ID: `" + chatId + "`\nДля доступа добавьте этот ID в настройки веб-админки на телевизоре.");
                return;
            }

            // 2a. Handle incoming voice or audio messages from parents -> play on TV speakers
            if (msg.has("voice") || msg.has("audio")) {
                JSONObject media = msg.has("voice") ? msg.optJSONObject("voice") : msg.optJSONObject("audio");
                String fileId = media != null ? media.optString("file_id") : "";
                if (!fileId.isEmpty()) {
                    downloadAndPlayVoice(chatId, fileId);
                } else {
                    sendMessageWithMenu(chatId, "⚠️ Не удалось получить файл голосового сообщения.");
                }
                return;
            }

            if (text.startsWith("/start") || text.startsWith("/help") || text.equalsIgnoreCase("меню") || text.equals("/menu")) {
                sendMessageWithMenu(chatId, "📺 *TVUsage Free Bot*\nУправление родительским контролем на телевизоре.\n\n" +
                        "• `<число>` (например `30`) — установить остаток минут на сегодня\n" +
                        "• `+<число>` / `-<число>` (например `+20` или `-15`) — быстро добавить или забрать минуты\n" +
                        "• `/set <мин>` — установить точный остаток времени\n" +
                        "• `/grant <мин>` — добавить минуты\n" +
                        "• `/take <мин>` — убавить (забрать) минуты\n" +
                        "• `/unlock` — режим родителя до сна ТВ\n" +
                        "• `/lock` — заблокировать сейчас\n" +
                        "• `/reset_pin` — сбросить забытый пароль на `⬆️ ⬆️ ⬇️ ⬇️`\n" +
                        "• `/off` — выключить ТВ (в сон)\n" +
                        "• 🎙️ Отправьте *голосовое сообщение*, чтобы оно прозвучало на ТВ!\n\n" +
                        "Либо используйте кнопки меню ниже:");
            } else if (text.startsWith("/status") || text.contains("Статус") || text.contains("статистика")) {
                sendDetailedStatus(chatId);
            } else if (text.startsWith("/history") || text.contains("История") || text.contains("Хронология")) {
                sendTimelineHistory(chatId);
            } else if (text.startsWith("/set")) {
                String[] parts = text.split(" ");
                if (parts.length > 1) {
                    try {
                        int targetMins = Integer.parseInt(parts[1].trim());
                        prefs.setRemainingMinutesToday(targetMins);
                        broadcastTimeChanged("Остаток времени обновлен: " + targetMins + " мин.");
                        sendMessageWithMenu(chatId, "⏱️ Остаток времени на сегодня установлен: *" + targetMins + " мин* (из " + prefs.getTotalEffectiveLimitMinutes() + " мин).");
                    } catch (NumberFormatException e) {
                        sendMessageWithMenu(chatId, "⚠️ Укажите число минут, например: `/set 25`");
                    }
                } else {
                    sendMessageWithMenu(chatId, "⚠️ Укажите число минут, например: `/set 25`");
                }
            } else if (text.startsWith("/grant")) {
                String[] parts = text.split(" ");
                int mins = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 30;
                prefs.addGrantMinutes(mins);
                broadcastTimeChanged("Родители добавили +" + mins + " мин!");
                sendMessageWithMenu(chatId, "✅ Добавлено +" + mins + " мин просмотра!\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
            } else if (text.startsWith("/take")) {
                String[] parts = text.split(" ");
                int mins = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 15;
                prefs.deductMinutes(mins);
                broadcastTimeChanged("Родители уменьшили время на " + mins + " мин.");
                sendMessageWithMenu(chatId, "🔻 Убавлено -" + mins + " мин просмотра.\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
            } else if (text.matches("^[+-]\\d+$")) {
                // Quick shortcut: +15, -20
                int delta = Integer.parseInt(text);
                if (delta >= 0) {
                    prefs.addGrantMinutes(delta);
                    broadcastTimeChanged("Родители добавили +" + delta + " мин!");
                    sendMessageWithMenu(chatId, "✅ Добавлено +" + delta + " мин просмотра!\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
                } else {
                    int deduct = -delta;
                    prefs.deductMinutes(deduct);
                    broadcastTimeChanged("Родители уменьшили время на " + deduct + " мин.");
                    sendMessageWithMenu(chatId, "🔻 Убавлено -" + deduct + " мин просмотра.\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
                }
            } else if (text.matches("^\\d+$")) {
                // Quick shortcut: plain digits like "25" or "40" sets remaining minutes
                int targetMins = Integer.parseInt(text);
                prefs.setRemainingMinutesToday(targetMins);
                broadcastTimeChanged("Остаток времени обновлен: " + targetMins + " мин.");
                sendMessageWithMenu(chatId, "⏱️ Остаток времени на сегодня установлен: *" + targetMins + " мин* (из " + prefs.getTotalEffectiveLimitMinutes() + " мин).");
            } else if (text.equals("👑 Взрослый режим") || text.startsWith("/unlock")) {
                prefs.setUnlockedUntilSleep(true);
                prefs.setForceLocked(false);
                broadcastTimeChanged("Режим родителя включен: без ограничений");
                sendMessageWithMenu(chatId, "👑 *Режим родителя включен!*\nОграничения сняты до выключения/сна телевизора.");
            } else if (text.equals("🛡️ Детский режим")) {
                prefs.setUnlockedUntilSleep(false);
                prefs.setForceLocked(false);
                sendMessageWithMenu(chatId, "🛡️ *Детский контроль активен!*\nТаймер отслеживает просмотр контролируемых программ.\nОсталось: " + prefs.getRemainingMinutes() + " мин.");
            } else if (text.equals("🔒 Блокировать сейчас") || text.startsWith("/lock")) {
                prefs.setUnlockedUntilSleep(false);
                prefs.setForceLocked(true);
                sendMessageWithMenu(chatId, "🔒 *Телевизор немедленно заблокирован!*\nЭкран ввода пароля отобразится при просмотре контролируемых приложений.");
            } else if (text.equals("🌙 Выключить ТВ (в сон)") || text.startsWith("/off") || text.contains("Выключить")) {
                com.tvusage.free.util.TvControlHelper.sleepTv(context);
                sendMessageWithMenu(chatId, "🌙 *Телевизор переведен в спящий режим (Standby).*");
            } else if (text.startsWith("/reset_pin") || text.equals("🔑 Сбросить пароль")) {
                prefs.resetParentPinToDefault();
                broadcastTimeChanged("Пароль сброшен родителями на стандартный!");
                sendMessageWithMenu(chatId, "🔑 *Пароль сброшен!*\nНовый пароль: `⬆️ ⬆️ ⬇️ ⬇️` (`UP,UP,DOWN,DOWN`)\nТаймаут ожидания снят.");
            } else if (text.equals("🔄 Сбросить счетчик сегодня") || text.startsWith("/reset")) {
                prefs.resetTodayUsage();
                broadcastTimeChanged("Счетчик за сегодня сброшен на 0");
                sendMessageWithMenu(chatId, "🔄 *Счетчик за сегодня успешно сброшен на 0!*\nОсталось времени: " + prefs.getRemainingMinutes() + " мин.");
            } else if (text.equals("⏱️ Изменить время") || text.equals("➕ Добавить время") || text.contains("Добавить время") || text.contains("Изменить время")) {
                sendAddTimeInlineButtons(chatId);
            } else {
                sendMessageWithMenu(chatId, "Неизвестная команда. Отправьте число минут (например `30` или `+15`), либо выберите действие из меню:");
            }
        }
    }

    private void broadcastTimeChanged(String message) {
        try {
            android.content.Intent intent = new android.content.Intent(com.tvusage.free.ui.LockActivity.ACTION_TIME_CHANGED);
            intent.putExtra(com.tvusage.free.ui.LockActivity.EXTRA_GRANTED_MESSAGE, message);
            context.sendBroadcast(intent);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void sendDetailedStatus(String chatId) {
        int usedSec = prefs.getTodayUsageSeconds();
        int usedMin = usedSec / 60;
        int remMin = prefs.getRemainingMinutes();
        int baseLimit = prefs.getDailyLimitMinutes();
        int bonusMin = prefs.getBonusMinutes();
        int totalLimit = prefs.getTotalEffectiveLimitMinutes();
        boolean unlocked = prefs.isUnlockedUntilSleep();
        boolean forceLocked = prefs.isForceLocked();

        boolean isScreenOn = com.tvusage.free.service.UsageMonitorService.isTvScreenOn();
        String activePkg = com.tvusage.free.service.UsageMonitorService.getActivePackage();
        String activeAppLabel = getAppLabel(activePkg);
        boolean isActiveRestricted = prefs.isPackageRestricted(activePkg);

        String screenStatus = isScreenOn ? "🟢 *ВКЛЮЧЕН* (работает)" : "🔴 *ВЫКЛЮЧЕН* (режим сна)";

        String modeText;
        if (unlocked) {
            modeText = "👑 *Взрослый режим* (без ограничений до сна ТВ)";
        } else if (forceLocked) {
            modeText = "🔒 *Принудительно заблокирован*";
        } else {
            modeText = "🛡️ *Детский контроль активен*";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("📊 *Статус и аналитика ТВ*\n\n");
        sb.append("• *Экран ТВ:* ").append(screenStatus).append("\n");
        if (isScreenOn && !activePkg.isEmpty()) {
            sb.append("• *Сейчас на экране:* *").append(activeAppLabel).append("* ")
              .append(isActiveRestricted ? "🔒 _(контролируется)_" : "▫️ _(без ограничений)_").append("\n");
        }
        sb.append("• *Режим:* ").append(modeText).append("\n\n");

        sb.append("⏱️ *Контролируемое время:*\n");
        sb.append("• Использовано: *").append(usedMin).append(" мин* (").append(usedSec).append(" сек)\n");
        sb.append("• Базовый лимит: ").append(baseLimit > 0 ? (baseLimit + " мин") : "Без лимита").append("\n");
        if (bonusMin > 0) {
            sb.append("• Бонусное время сегодня: +").append(bonusMin).append(" мин\n");
        }
        sb.append("• Доступно осталось: *").append(remMin).append(" мин* (из ").append(totalLimit).append(" мин)\n");

        // Progress bar
        if (totalLimit > 0) {
            int percent = Math.min(100, (usedMin * 100) / totalLimit);
            int filledBars = (percent * 10) / 100;
            StringBuilder bar = new StringBuilder("[");
            for (int i = 0; i < 10; i++) {
                bar.append(i < filledBars ? "█" : "░");
            }
            bar.append("] ").append(percent).append("%");
            sb.append("• Прогресс: `").append(bar.toString()).append("`\n\n");
        } else {
            sb.append("\n");
        }

        String ip = com.tvusage.free.util.NetworkUtils.getLocalIpAddress();
        if (ip != null && !ip.isEmpty()) {
            sb.append("🌐 *Веб-панель:* `http://").append(ip).append(":8080`\n\n");
        }

        sb.append("📱 *Топ приложений за сегодня:*\n");
        try {
            java.util.List<com.tvusage.free.util.UsageStatsHelper.AppStatItem> stats =
                    com.tvusage.free.util.UsageStatsHelper.getAppStats(context, com.tvusage.free.util.UsageStatsHelper.Period.DAY);
            int count = 0;
            for (com.tvusage.free.util.UsageStatsHelper.AppStatItem item : stats) {
                if (item.totalTimeMs < 60000) continue; // Skip apps with less than 1 min
                String mark = item.isRestricted ? "🔒" : "▫️";
                sb.append(mark).append(" *").append(item.label).append("*: ")
                        .append(item.getFormattedTime()).append("\n");
                count++;
                if (count >= 5) break; // Top 5 apps
            }
            if (count == 0) {
                sb.append("_(нет активности за сегодня)_\n");
            }
        } catch (Exception e) {
            sb.append("_(не удалось получить системную статистику)_\n");
        }

        sendMessageWithMenu(chatId, sb.toString());
    }

    private String getAppLabel(String packageName) {
        if (packageName == null || packageName.isEmpty()) return "Рабочий стол";
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            android.content.pm.ApplicationInfo info = pm.getApplicationInfo(packageName, 0);
            return pm.getApplicationLabel(info).toString();
        } catch (Exception e) {
            return packageName;
        }
    }

    private void sendAddTimeInlineButtons(String chatId) {
        String token = prefs.getTgBotToken();
        if (token.isEmpty()) return;

        String keyboardJson = "{\"inline_keyboard\":[" +
                "[{\"text\":\"➕ +15 мин\",\"callback_data\":\"grant_15\"}," +
                "{\"text\":\"➕ +30 мин\",\"callback_data\":\"grant_30\"}," +
                "{\"text\":\"➕ +1 час\",\"callback_data\":\"grant_60\"}]," +
                "[{\"text\":\"➖ -15 мин\",\"callback_data\":\"take_15\"}," +
                "{\"text\":\"➖ -30 мин\",\"callback_data\":\"take_30\"}]," +
                "[{\"text\":\"🔄 Сбросить счетчик сегодня\",\"callback_data\":\"grant_0\"}]" +
                "]}";

        RequestBody body = new FormBody.Builder()
                .add("chat_id", chatId)
                .add("text", "⏱️ *Управление временем просмотра:*\n\n" +
                        "• Выберите быструю кнопку ниже\n" +
                        "• Либо отправьте *число* сообщением (например, `20` установит остаток 20 мин, `+10` добавит 10 мин, `-15` отнимет 15 мин)\n" +
                        "• Текущий остаток: *" + prefs.getRemainingMinutes() + " мин*")
                .add("parse_mode", "Markdown")
                .add("reply_markup", keyboardJson)
                .build();

        Request req = new Request.Builder()
                .url("https://api.telegram.org/bot" + token + "/sendMessage")
                .post(body)
                .build();

        client.newCall(req).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {}
            @Override
            public void onResponse(Call call, Response response) throws IOException {
                response.close();
            }
        });
    }

    /**
     * Sends an alert to all configured parent Telegram chats when a wrong PIN is entered.
     */
    public static void sendWrongPinAlert(Context context, String enteredPin, String source, int attemptNumber, int timeoutSec) {
        AppPreferences prefs = new AppPreferences(context);
        String token = prefs.getTgBotToken();
        String configured = prefs.getTgChatId().trim();
        if (token.isEmpty() || configured.isEmpty()) return;

        String prettyArrows = formatPinArrows(enteredPin);
        StringBuilder msg = new StringBuilder();
        msg.append("🚨 *Неверный ввод пароля!*\n");
        msg.append("• Место: ").append(source).append("\n");
        msg.append("• Введено: `").append(prettyArrows).append("`\n");
        if (attemptNumber > 0) {
            msg.append("• Попытка №").append(attemptNumber);
            if (timeoutSec > 0) {
                msg.append(" (таймаут ").append(timeoutSec).append(" сек)");
            }
            msg.append("\n");
        }

        String keyboardJson = "{\"inline_keyboard\":[[" +
                "{\"text\":\"🔑 Сбросить пароль\",\"callback_data\":\"reset_pin\"}," +
                "{\"text\":\"🌙 Выключить ТВ\",\"callback_data\":\"sleep_tv\"}" +
                "]]}";

        OkHttpClient client = new OkHttpClient();
        for (String targetChatId : configured.split(",")) {
            String cleanId = targetChatId.trim();
            if (cleanId.isEmpty()) continue;

            RequestBody body = new FormBody.Builder()
                    .add("chat_id", cleanId)
                    .add("text", msg.toString())
                    .add("parse_mode", "Markdown")
                    .add("reply_markup", keyboardJson)
                    .build();

            Request req = new Request.Builder()
                    .url("https://api.telegram.org/bot" + token + "/sendMessage")
                    .post(body)
                    .build();

            client.newCall(req).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {}
                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    response.close();
                }
            });
        }
    }

    private static String formatPinArrows(String rawPin) {
        if (rawPin == null || rawPin.trim().isEmpty()) return "(пусто)";
        String[] parts = rawPin.split(",");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            String clean = p.trim().toUpperCase();
            if (sb.length() > 0) sb.append(" ");
            switch (clean) {
                case "UP": sb.append("⬆️"); break;
                case "DOWN": sb.append("⬇️"); break;
                case "LEFT": sb.append("⬅️"); break;
                case "RIGHT": sb.append("➡️"); break;
                default: sb.append(clean); break;
            }
        }
        return sb.toString();
    }

    /**
     * Downloads a Telegram voice/audio file via getFile and plays it through the TV speakers.
     */
    private void downloadAndPlayVoice(String chatId, String fileId) {
        new Thread(() -> {
            String token = prefs.getTgBotToken();
            if (token.isEmpty()) return;

            File tempFile = null;
            try {
                // 1. Resolve file_path from Telegram getFile API
                Request metaReq = new Request.Builder()
                        .url("https://api.telegram.org/bot" + token + "/getFile?file_id=" + fileId)
                        .build();
                String filePath = null;
                try (Response metaResp = client.newCall(metaReq).execute()) {
                    if (metaResp.isSuccessful() && metaResp.body() != null) {
                        JSONObject json = new JSONObject(metaResp.body().string());
                        if (json.optBoolean("ok")) {
                            filePath = json.getJSONObject("result").optString("file_path");
                        }
                    }
                }

                if (filePath == null || filePath.isEmpty()) {
                    sendMessageWithMenu(chatId, "⚠️ Не удалось получить путь к голосовому файлу.");
                    return;
                }

                // 2. Download the audio bytes to app cache
                tempFile = new File(context.getCacheDir(), "tg_voice_" + System.currentTimeMillis() + ".ogg");
                Request dlReq = new Request.Builder()
                        .url("https://api.telegram.org/file/bot" + token + "/" + filePath)
                        .build();
                try (Response dlResp = client.newCall(dlReq).execute()) {
                    if (!dlResp.isSuccessful() || dlResp.body() == null) {
                        sendMessageWithMenu(chatId, "⚠️ Ошибка скачивания голосового сообщения.");
                        return;
                    }
                    try (InputStream is = dlResp.body().byteStream();
                         FileOutputStream fos = new FileOutputStream(tempFile)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = is.read(buf)) != -1) {
                            fos.write(buf, 0, len);
                        }
                    }
                }

                final File audioFile = tempFile;
                mainHandler.post(() -> {
                    Toast.makeText(context, "🔊 Голосовое сообщение от родителей", Toast.LENGTH_LONG).show();
                    playAudioFile(audioFile, chatId);
                });
            } catch (Exception e) {
                e.printStackTrace();
                if (tempFile != null && tempFile.exists()) {
                    tempFile.delete();
                }
                sendMessageWithMenu(chatId, "⚠️ Не удалось воспроизвести голосовое: " + e.getMessage());
            }
        }).start();
    }

    private void playAudioFile(File audioFile, String chatId) {
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build());
            mp.setDataSource(audioFile.getAbsolutePath());
            mp.setOnCompletionListener(player -> {
                player.release();
                if (audioFile.exists()) audioFile.delete();
            });
            mp.setOnErrorListener((player, what, extra) -> {
                player.release();
                if (audioFile.exists()) audioFile.delete();
                sendMessageWithMenu(chatId, "⚠️ Ошибка воспроизведения аудио на ТВ (code " + what + ").");
                return true;
            });
            mp.prepare();
            mp.start();
            sendMessageWithMenu(chatId, "🔊 Голосовое сообщение воспроизводится на телевизоре!");
        } catch (Exception e) {
            mp.release();
            if (audioFile.exists()) audioFile.delete();
            sendMessageWithMenu(chatId, "⚠️ Ошибка запуска MediaPlayer: " + e.getMessage());
        }
    }

    public static void sendAskTimeRequest(Context context) {
        AppPreferences prefs = new AppPreferences(context);
        String token = prefs.getTgBotToken();
        String configured = prefs.getTgChatId().trim();
        if (token.isEmpty() || configured.isEmpty()) return;

        String[] chatIds = configured.split(",");
        OkHttpClient client = new OkHttpClient();
        String keyboardJson = "{\"inline_keyboard\":[[" +
                "{\"text\":\"+15 мин\",\"callback_data\":\"grant_15\"}," +
                "{\"text\":\"+30 мин\",\"callback_data\":\"grant_30\"}," +
                "{\"text\":\"+1 час\",\"callback_data\":\"grant_60\"}," +
                "{\"text\":\"Отклонить\",\"callback_data\":\"reject\"}" +
                "]]}";

        for (String targetChatId : chatIds) {
            String cleanId = targetChatId.trim();
            if (cleanId.isEmpty()) continue;

            RequestBody body = new FormBody.Builder()
                    .add("chat_id", cleanId)
                    .add("text", "🚨 Ребенок просит дополнительное время на телевизоре!\nТекущий остаток: " + prefs.getRemainingMinutes() + " мин.")
                    .add("reply_markup", keyboardJson)
                    .build();

            Request req = new Request.Builder()
                    .url("https://api.telegram.org/bot" + token + "/sendMessage")
                    .post(body)
                    .build();

            client.newCall(req).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {}
                @Override
                public void onResponse(Call call, Response response) throws IOException {
                    response.close();
                }
            });
        }
    }

    private void sendMessageWithMenu(String chatId, String text) {
        String token = prefs.getTgBotToken();
        if (token.isEmpty()) return;

        // Persistent Reply Keyboard with convenient quick actions
        String menuJson = "{\"keyboard\":[" +
                "[{\"text\":\"📊 Статус и статистика\"},{\"text\":\"🕒 История за сегодня\"}]," +
                "[{\"text\":\"👑 Взрослый режим\"},{\"text\":\"🛡️ Детский режим\"}]," +
                "[{\"text\":\"🔒 Блокировать сейчас\"},{\"text\":\"🌙 Выключить ТВ (в сон)\"}]," +
                "[{\"text\":\"⏱️ Изменить время\"},{\"text\":\"🔄 Сбросить счетчик сегодня\"}]" +
                "],\"resize_keyboard\":true,\"is_persistent\":true}";

        RequestBody body = new FormBody.Builder()
                .add("chat_id", chatId)
                .add("text", text)
                .add("parse_mode", "Markdown")
                .add("reply_markup", menuJson)
                .build();

        Request req = new Request.Builder()
                .url("https://api.telegram.org/bot" + token + "/sendMessage")
                .post(body)
                .build();

        client.newCall(req).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {}
            @Override
            public void onResponse(Call call, Response response) throws IOException {
                response.close();
            }
        });
    }

    private void sendTimelineHistory(String chatId) {
        java.util.List<com.tvusage.free.util.UsageStatsHelper.ActivityInterval> timeline =
                com.tvusage.free.util.UsageStatsHelper.getTodayTimeline(context);

        if (timeline == null || timeline.isEmpty()) {
            sendMessageWithMenu(chatId, "🕒 *История за сегодня:*\nЗа сегодня включений ТВ не зафиксировано (телевизор был выключен).");
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("🕒 *Хронология активности ТВ за сегодня:*\n\n");

        long totalWatchedMin = 0;
        // Show reverse order: latest sessions first
        for (int i = timeline.size() - 1; i >= 0; i--) {
            com.tvusage.free.util.UsageStatsHelper.ActivityInterval interval = timeline.get(i);
            String tag = interval.isRestricted ? "🔒" : "▫️";
            sb.append("• `").append(interval.getFormattedRange()).append("` (")
              .append(interval.getDurationMinutes()).append(" мин) — ")
              .append(tag).append(" *").append(interval.label).append("*\n");
            totalWatchedMin += interval.getDurationMinutes();
        }

        sb.append("\n📺 *Всего сессий включения:* ").append(timeline.size()).append("\n");
        sb.append("⏳ *Суммарное время работы:* ").append(totalWatchedMin / 60 > 0 ? (totalWatchedMin / 60 + " ч ") : "")
          .append(totalWatchedMin % 60).append(" мин");

        sendMessageWithMenu(chatId, sb.toString());
    }
}
