package com.dexterous.flutterlocalnotifications;

import android.content.Context;
import android.os.Looper;
import io.flutter.embedding.engine.plugins.FlutterPlugin.FlutterPluginBinding;
import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.MethodCall;
import io.flutter.plugin.common.StandardMessageCodec;
import io.flutter.plugin.common.StandardMethodCodec;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Drives the real plugin through its method channel, encoding calls and decoding replies as the
 * Dart side does. Calls must be made on the main thread, where Flutter delivers them.
 */
final class FakeDart implements BinaryMessenger {
  /** The answer to one call; {@link #done} is written last. */
  static final class Reply {
    volatile Object value;
    /** Not null when the call failed: the code of Dart's PlatformException. */
    volatile String errorCode;

    volatile String errorMessage;
    volatile boolean onMainThread;
    volatile boolean done;
  }

  /** Java's decodeEnvelope rejects the stack trace MethodChannel may append; Dart's does not. */
  private static final class EnvelopeReader extends StandardMessageCodec {
    Object read(ByteBuffer envelope) {
      return readValue(envelope);
    }
  }

  final FlutterPluginBinding binding;
  final FlutterLocalNotificationsPlugin plugin = new FlutterLocalNotificationsPlugin();
  private BinaryMessageHandler handler;

  FakeDart(Context context) {
    binding = new FlutterPluginBinding(context, null, this, null, null, null, null);
    plugin.onAttachedToEngine(binding);
  }

  Reply call(String method, Object arguments) {
    final Reply reply = new Reply();
    ByteBuffer message =
        StandardMethodCodec.INSTANCE.encodeMethodCall(new MethodCall(method, arguments));
    message.flip();
    handler.onMessage(
        message,
        envelope -> {
          reply.onMainThread = Looper.myLooper() == Looper.getMainLooper();
          envelope.flip();
          envelope.order(ByteOrder.nativeOrder());
          EnvelopeReader reader = new EnvelopeReader();
          if (envelope.get() == 0) {
            reply.value = reader.read(envelope);
          } else {
            reply.errorCode = (String) reader.read(envelope);
            reply.errorMessage = (String) reader.read(envelope);
          }
          reply.done = true;
        });
    return reply;
  }

  Reply schedule(int id, long dueMs) {
    return schedule(id, dueMs, "alarmClock");
  }

  /** A `schedule` call shaped like a prayer alarm. */
  Reply schedule(int id, long dueMs, String scheduleMode) {
    return call("schedule", notification(id, dueMs, scheduleMode));
  }

  static Map<String, Object> notification(int id, long dueMs, String scheduleMode) {
    Map<String, Object> style = new HashMap<>();
    style.put("htmlFormatTitle", false);
    style.put("htmlFormatContent", false);

    Map<String, Object> android = new HashMap<>();
    android.put("scheduleMode", scheduleMode);
    android.put("style", 0);
    android.put("styleInformation", style);
    android.put("channelId", "_athan_player_channel");
    android.put("channelName", "Athan");
    android.put("channelDescription", "Plays the athan at each prayer time");
    android.put("channelShowBadge", true);
    android.put("channelAction", 1);
    android.put("importance", 4);
    android.put("priority", 2);
    android.put("playSound", false);
    android.put("enableVibration", true);
    android.put("enableLights", false);
    android.put("groupKey", "com.mbh.prayertimes.I_MUSLIM");
    android.put("setAsGroupSummary", false);
    android.put("groupAlertBehavior", 0);
    android.put("autoCancel", true);
    android.put("ongoing", false);
    android.put("onlyAlertOnce", false);
    android.put("showWhen", true);
    android.put("showProgress", false);
    android.put("icon", null);

    Map<String, Object> arguments = new HashMap<>();
    arguments.put("id", id);
    arguments.put("title", "Maghrib - 18:42");
    arguments.put("body", "It is time for the Maghrib prayer in Istanbul");
    arguments.put("millisecondsSinceEpoch", dueMs);
    arguments.put("platformSpecifics", android);
    arguments.put(
        "payload",
        "{\"title\":\"Maghrib - 18:42\",\"subtitle\":\"It is time for the Maghrib prayer in"
            + " Istanbul\",\"date\":\"2026-12-31T18:42:00.000\",\"type\":\"prayer\",\"prayerDate\":"
            + "\"2026-12-31T18:42:00.000\",\"prayerIndex\":4,\"silentDelaySec\":240,"
            + "\"athanSound\":\"affasi\"}");
    return arguments;
  }

  @Override
  public void setMessageHandler(String channel, BinaryMessageHandler handler) {
    this.handler = handler;
  }

  @Override
  public void send(String channel, ByteBuffer message) {}

  @Override
  public void send(String channel, ByteBuffer message, BinaryReply callback) {}
}
