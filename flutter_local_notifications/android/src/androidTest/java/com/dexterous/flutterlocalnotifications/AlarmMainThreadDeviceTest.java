package com.dexterous.flutterlocalnotifications;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import com.dexterous.flutterlocalnotifications.FakeDart.Reply;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * The plugin against the real AlarmManager: how long its alarm loops keep the main thread busy, and
 * which alarms are left afterwards according to {@code dumpsys alarm}. The time per alarm depends on
 * the device; read it with {@code adb logcat -s AlarmMainThread}.
 */
public class AlarmMainThreadDeviceTest {
  private static final String TAG = "AlarmMainThread";
  private static final int[] SIZES = {50, 200, 450};

  /** Unprotected, so a test can send it; the receiver treats it like BOOT_COMPLETED. */
  private static final String BOOT = "com.htc.intent.action.QUICKBOOT_POWERON";

  private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
  private final Context context = instrumentation.getTargetContext().getApplicationContext();
  private final Handler main = new Handler(Looper.getMainLooper());
  private FakeDart dart;

  @Before
  public void setUp() throws Exception {
    shell("appops set " + context.getPackageName() + " SCHEDULE_EXACT_ALARM allow");
    dart = onMain(() -> new FakeDart(context));
    clear();
  }

  @After
  public void clear() throws Exception {
    await(onMain(() -> dart.call("cancelAll", null)));
    assertEquals(0, alarmCount());
  }

  @Test
  public void cancelAllPending_keepsMainThreadFree() throws Exception {
    for (int size : SIZES) {
      scheduleAll(1, size);
      assertEquals(size, alarmCount());
      long start = SystemClock.elapsedRealtime();
      final Reply[] reply = new Reply[1];
      long blocked =
          longestMainThreadBlock(
              () -> reply[0] = dart.call("cancelAllPendingNotifications", null),
              () -> reply[0].done);
      report("cancel", size, blocked, start);
      assertNull(reply[0].errorCode);
      assertEquals(0, alarmCount());
      assertEquals(0, pendingCount());
    }
  }

  @Test
  public void bootReschedule_keepsMainThreadFree() throws Exception {
    for (int size : SIZES) {
      scheduleAll(1, size);
      // Alarms are gone after a reboot while the cache is kept.
      cancelAlarmsOnly(1, size);
      assertEquals(0, alarmCount());
      long start = SystemClock.elapsedRealtime();
      final CountDownLatch delivered = new CountDownLatch(1);
      long blocked =
          longestMainThreadBlock(() -> sendBoot(delivered), () -> delivered.getCount() == 0);
      report("boot", size, blocked, start);
      assertEquals(size, alarmCount());
      assertEquals(size, pendingCount());
      clear();
    }
  }

  /** The phone was off for so long that every alarm is past due: nothing is set, all is dropped. */
  @Test
  public void bootWithOnlyStaleAlarms_keepsMainThreadFree() throws Exception {
    for (int size : SIZES) {
      scheduleAll(1, size);
      cancelAlarmsOnly(1, size);
      android.content.SharedPreferences cache =
          context.getSharedPreferences("scheduled_notifications", Context.MODE_PRIVATE);
      String stale =
          cache
              .getString("scheduled_notifications", null)
              .replaceAll("\"millisecondsSinceEpoch\":\\d+", "\"millisecondsSinceEpoch\":1");
      assertTrue(cache.edit().putString("scheduled_notifications", stale).commit());
      long start = SystemClock.elapsedRealtime();
      final CountDownLatch delivered = new CountDownLatch(1);
      long blocked =
          longestMainThreadBlock(() -> sendBoot(delivered), () -> delivered.getCount() == 0);
      report("boot-stale", size, blocked, start);
      assertEquals(0, alarmCount());
      assertEquals(0, pendingCount());
    }
  }

  /** What one Dart reset does: each call is awaited, and rewrites the whole cache. */
  @Test
  public void scheduleAll_keepsMainThreadFree() throws Exception {
    for (int size : SIZES) {
      long start = SystemClock.elapsedRealtime();
      final CountDownLatch scheduled = new CountDownLatch(1);
      long blocked =
          longestMainThreadBlock(
              () ->
                  new Thread(
                          () -> {
                            scheduleAll(1, size);
                            scheduled.countDown();
                          })
                      .start(),
              () -> scheduled.getCount() == 0);
      report("schedule", size, blocked, start);
      assertEquals(size, alarmCount());
      clear();
    }
  }

  @Test
  public void cancelAllThenSchedules_leavesExactlyTheNewAlarms() throws Exception {
    scheduleAll(1, 200);
    final long due = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1);
    // Nothing is awaited in between, and half of the ids are reused.
    Reply last =
        onMain(
            () -> {
              dart.call("cancelAllPendingNotifications", null);
              Reply reply = null;
              for (int id = 101; id <= 250; id++) reply = dart.schedule(id, due + id * 60_000L);
              return reply;
            });
    await(last);
    assertEquals(150, alarmCount());
    assertEquals(150, pendingCount());
  }

  @Test
  public void resetDuringBootReschedule_leavesExactlyTheNewAlarms() throws Exception {
    scheduleAll(1, 200);
    cancelAlarmsOnly(1, 200);
    final CountDownLatch delivered = new CountDownLatch(1);
    sendBoot(delivered);
    final long due = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1);
    Reply last =
        onMain(
            () -> {
              dart.call("cancelAllPendingNotifications", null);
              Reply reply = null;
              for (int id = 1001; id <= 1050; id++) reply = dart.schedule(id, due + id * 60_000L);
              return reply;
            });
    await(last);
    assertTrue(delivered.await(60, TimeUnit.SECONDS));
    assertEquals(50, pendingCount());
    assertEquals(50, alarmCount());
  }

  /** The real AlarmManager refuses the 501st alarm; Dart must get the same error as before. */
  @Test
  public void alarmLimit_reachesDartAsTheSameError() throws Exception {
    scheduleAll(1, 500);
    final long due = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(2);
    Reply reply = awaitDone(onMain(() -> dart.schedule(501, due)));
    assertEquals("error", reply.errorCode);
    assertTrue(reply.errorMessage, reply.errorMessage.contains("Maximum limit of concurrent alarms 500"));
    assertEquals(500, pendingCount());
    assertEquals(500, alarmCount());
  }

  /**
   * Logs the times. The largest run must block the main thread for a small part of its time only: a
   * ratio holds on a slow or busy device too.
   */
  private void report(String path, int size, long blockedMs, long start) {
    long totalMs = SystemClock.elapsedRealtime() - start;
    String times = path + " n=" + size + " mainBlockedMs=" + blockedMs + " totalMs=" + totalMs;
    Log.i(TAG, times);
    if (size == SIZES[SIZES.length - 1]) assertTrue(times, blockedMs < totalMs / 4);
  }

  /** Starts {@code action} on the main thread and times the slowest no-op posted until it ends. */
  private long longestMainThreadBlock(Runnable action, Callable<Boolean> finished)
      throws Exception {
    long longest = 0;
    final AtomicReference<Boolean> last = new AtomicReference<>(false);
    main.post(action);
    while (!last.get()) {
      final CountDownLatch ran = new CountDownLatch(1);
      long posted = SystemClock.uptimeMillis();
      main.post(
          () -> {
            ran.countDown();
            try {
              last.set(finished.call());
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          });
      assertTrue(ran.await(120, TimeUnit.SECONDS));
      longest = Math.max(longest, SystemClock.uptimeMillis() - posted);
      SystemClock.sleep(1);
    }
    return longest;
  }

  private void scheduleAll(int firstId, int count) {
    final long due = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1);
    for (int i = 0; i < count; i++) {
      final int id = firstId + i;
      await(onMain(() -> dart.schedule(id, due + id * 60_000L)));
    }
  }

  private void cancelAlarmsOnly(int firstId, int count) {
    android.app.AlarmManager alarms =
        (android.app.AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
    for (int id = firstId; id < firstId + count; id++) {
      alarms.cancel(
          android.app.PendingIntent.getBroadcast(
              context,
              id,
              new Intent(context, ScheduledNotificationReceiver.class),
              android.app.PendingIntent.FLAG_UPDATE_CURRENT
                  | android.app.PendingIntent.FLAG_IMMUTABLE));
    }
  }

  private void sendBoot(CountDownLatch delivered) {
    context.sendOrderedBroadcast(
        new Intent(BOOT).setClass(context, ScheduledNotificationBootReceiver.class),
        null,
        new android.content.BroadcastReceiver() {
          @Override
          public void onReceive(Context context, Intent intent) {
            delivered.countDown();
          }
        },
        main,
        0,
        null,
        null);
  }

  private int pendingCount() throws Exception {
    return ((List<?>) await(onMain(() -> dart.call("pendingNotificationRequests", null))).value)
        .size();
  }

  /** This app's alarms still set in the system. */
  private int alarmCount() throws Exception {
    String header = "#\\d+: Alarm\\{\\S+ type \\d+ origWhen \\d+ whenElapsed \\d+ " + context.getPackageName() + "\\}";
    Pattern alarm = Pattern.compile(header);
    int count = 0;
    for (String line : shell("dumpsys alarm")) if (alarm.matcher(line).find()) count++;
    return count;
  }

  private List<String> shell(String command) throws Exception {
    List<String> lines = new ArrayList<>();
    ParcelFileDescriptor out = instrumentation.getUiAutomation().executeShellCommand(command);
    try (BufferedReader reader =
        new BufferedReader(
            new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(out)))) {
      for (String line; (line = reader.readLine()) != null; ) lines.add(line);
    }
    return lines;
  }

  private Reply await(Reply reply) {
    awaitDone(reply);
    assertNull(reply.errorCode);
    assertTrue("replied off the main thread", reply.onMainThread);
    return reply;
  }

  private Reply awaitDone(Reply reply) {
    long deadline = SystemClock.uptimeMillis() + 60_000;
    while (!reply.done && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(1);
    assertTrue("no reply", reply.done);
    return reply;
  }

  private <T> T onMain(Callable<T> work) {
    final AtomicReference<T> value = new AtomicReference<>();
    final AtomicReference<Exception> error = new AtomicReference<>();
    instrumentation.runOnMainSync(
        () -> {
          try {
            value.set(work.call());
          } catch (Exception e) {
            error.set(e);
          }
        });
    if (error.get() != null) throw new AssertionError(error.get());
    return value.get();
  }
}
