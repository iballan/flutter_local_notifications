package com.dexterous.flutterlocalnotifications;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Looper;
import androidx.test.core.app.ApplicationProvider;
import com.dexterous.flutterlocalnotifications.FakeDart.Reply;
import com.dexterous.flutterlocalnotifications.models.NotificationDetails;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * Every AlarmManager call is a synchronous Binder call, and there is one per stored notification
 * (up to 500), so the main thread must never make them. Whatever runs in the background must still
 * leave the same alarms and cache as calls made one after the other.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31, shadows = AlarmMainThreadTest.RecordingAlarmManager.class)
public class AlarmMainThreadTest {

  /** Records where alarms are set and cancelled, and can be slow or refuse one like the system. */
  @Implements(AlarmManager.class)
  public static class RecordingAlarmManager extends ShadowAlarmManager {
    static final AtomicInteger calls = new AtomicInteger();
    static final AtomicInteger callsOnMain = new AtomicInteger();
    static volatile int delayMs;
    static volatile int refusedId;

    /** The shadow replaces an alarm by calling cancel first. */
    private static volatile boolean setting;

    static void resetRecording() {
      calls.set(0);
      callsOnMain.set(0);
      delayMs = 0;
      refusedId = -1;
    }

    private static void record() {
      calls.incrementAndGet();
      if (Looper.myLooper() == Looper.getMainLooper()) callsOnMain.incrementAndGet();
      if (delayMs == 0) return;
      try {
        Thread.sleep(delayMs);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }

    @Implementation
    @Override
    protected void setAlarmClock(AlarmManager.AlarmClockInfo info, PendingIntent operation) {
      record();
      if (shadowOf(operation).getRequestCode() == refusedId) {
        throw new IllegalStateException(
            "Maximum limit of concurrent alarms 500 reached for uid: u0a1, callingPackage: test");
      }
      setting = true;
      super.setAlarmClock(info, operation);
      setting = false;
    }

    @Implementation
    @Override
    protected void cancel(PendingIntent operation) {
      if (!setting) record();
      super.cancel(operation);
    }
  }

  private static final String BOOT = Intent.ACTION_BOOT_COMPLETED;

  private final Context context = ApplicationProvider.getApplicationContext();
  private final long due = System.currentTimeMillis() + 24 * 3600_000L;
  private FakeDart dart;

  @Before
  public void setUp() {
    RecordingAlarmManager.resetRecording();
    dart = new FakeDart(context);
    // A posted notification needs a default icon and opens the launcher activity.
    context
        .getSharedPreferences("notification_plugin_cache", Context.MODE_PRIVATE)
        .edit()
        .putString("defaultIcon", "icon")
        .apply();
    ComponentName launcher = new ComponentName(context, "Launcher");
    IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
    filter.addCategory(Intent.CATEGORY_LAUNCHER);
    ShadowPackageManager packages = shadowOf(context.getPackageManager());
    packages.addActivityIfNotPresent(launcher);
    try {
      packages.addIntentFilterForActivity(launcher, filter);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  @After
  public void drain() {
    RecordingAlarmManager.resetRecording();
    // The background queue outlives a test: leave it empty.
    pending();
  }

  @Test
  public void cancelAllPending_cancelsOffTheMainThread_beforeReplyingOnIt() {
    scheduleAll(1, 60);
    RecordingAlarmManager.resetRecording();
    RecordingAlarmManager.delayMs = 1;

    Reply reply = dart.call("cancelAllPendingNotifications", null);
    await(() -> reply.done);

    assertEquals(60, RecordingAlarmManager.calls.get());
    assertEquals("alarm calls on the main thread", 0, RecordingAlarmManager.callsOnMain.get());
    assertTrue(reply.onMainThread);
    assertNull(reply.errorCode);
    assertEquals(ids(), alarms());
    assertEquals(ids(), pending());
  }

  @Test
  public void cancelAll_cancelsOffTheMainThread() {
    scheduleAll(1, 20);
    RecordingAlarmManager.resetRecording();

    ok(dart.call("cancelAll", null));

    assertEquals(20, RecordingAlarmManager.calls.get());
    assertEquals("alarm calls on the main thread", 0, RecordingAlarmManager.callsOnMain.get());
    assertEquals(ids(), alarms());
    assertEquals(ids(), pending());
  }

  @Test
  public void boot_reschedulesOffTheMainThread_andKeepsTheBroadcastUntilDone() {
    scheduleAll(1, 60);
    loseAlarms();
    RecordingAlarmManager.delayMs = 1;

    BroadcastReceiver receiver = boot();
    assertTrue("goAsync() keeps the process alive", shadowOf(receiver).wentAsync());
    await(() -> finished(receiver));

    assertEquals(60, RecordingAlarmManager.calls.get());
    assertEquals("alarm calls on the main thread", 0, RecordingAlarmManager.callsOnMain.get());
    assertEquals(range(1, 60), alarms());
    assertEquals(range(1, 60), pending());
  }

  @Test
  public void boot_dropsStaleOnes_andOneRefusedAlarmDoesNotStopTheRest() {
    scheduleAll(1, 10);
    ok(dart.schedule(11, System.currentTimeMillis() - 3600_000L));
    ok(dart.schedule(12, System.currentTimeMillis() - 7200_000L));
    loseAlarms();
    RecordingAlarmManager.refusedId = 5;

    BroadcastReceiver receiver = boot();
    await(() -> finished(receiver));

    assertEquals(ids(1, 2, 3, 4, 6, 7, 8, 9, 10), alarms());
    assertEquals(range(1, 10), pending());
  }

  /** The hazard of cancelling in the background: a late cancel would delete new prayer alarms. */
  @Test
  public void schedulesRightAfterACancelAll_allSurvive() {
    scheduleAll(1, 40);
    RecordingAlarmManager.delayMs = 1;

    dart.call("cancelAllPendingNotifications", null);
    for (int id = 21; id <= 60; id++) dart.schedule(id, due);

    assertEquals(range(21, 60), pending());
    assertEquals(range(21, 60), alarms());
  }

  @Test
  public void appResetDuringBootReschedule_leavesOnlyTheNewAlarms() {
    scheduleAll(1, 40);
    loseAlarms();
    RecordingAlarmManager.delayMs = 1;

    BroadcastReceiver receiver = boot();
    dart.call("cancelAllPendingNotifications", null);
    for (int id = 101; id <= 110; id++) dart.schedule(id, due);
    await(() -> finished(receiver));

    assertEquals(range(101, 110), pending());
    assertEquals(range(101, 110), alarms());
  }

  @Test
  public void refusedAlarm_reachesDartAsTheSameError_andIsNotStored() {
    RecordingAlarmManager.refusedId = 2;

    ok(dart.schedule(1, due));
    Reply refused = dart.schedule(2, due);
    ok(dart.schedule(3, due));

    // What MethodChannel sends for an exception thrown by onMethodCall.
    assertTrue(refused.onMainThread);
    assertEquals("error", refused.errorCode);
    assertEquals(
        "Maximum limit of concurrent alarms 500 reached for uid: u0a1, callingPackage: test",
        refused.errorMessage);
    assertEquals(ids(1, 3), alarms());
    assertEquals(ids(1, 3), pending());
  }

  @Test
  public void missingExactAlarmPermission_reachesDartAsTheSameError() {
    ShadowAlarmManager.setCanScheduleExactAlarms(false);

    Reply refused = dart.schedule(1, due, "exact");
    await(() -> refused.done);

    assertEquals("exact_alarms_not_permitted", refused.errorCode);
    assertEquals("Exact alarms are not permitted", refused.errorMessage);
    assertEquals(ids(), pending());
  }

  /** An athan due while the alarms are being re-armed is posted without waiting for all of them. */
  @Test
  public void alarmFiringDuringBoot_doesNotWaitForTheRest_andIsNotArmedAgain() {
    fire(99); // Load the classes first, so the time below is the wait.
    scheduleAll(1, 60);
    loseAlarms();
    RecordingAlarmManager.delayMs = 20;

    BroadcastReceiver receiver = boot();
    await(() -> RecordingAlarmManager.calls.get() >= 5);
    int before = RecordingAlarmManager.calls.get();
    fire(60);
    int during = RecordingAlarmManager.calls.get() - before;
    await(() -> finished(receiver));

    assertTrue("the firing alarm waited for " + during + " others", during < 20);
    assertNotNull(shadowOf(context.getSystemService(NotificationManager.class)).getNotification(60));
    assertEquals(range(1, 59), alarms());
    assertEquals(range(1, 59), pending());
  }

  /** A repeating notification sets itself again when it fires, maybe after it was cancelled. */
  @Test
  public void repeatingAlarmFiringDuringCancelAll_isCancelledToo() {
    ok(dart.call("periodicallyShow", repeating(1)));
    scheduleAll(2, 40);
    fire(99);
    RecordingAlarmManager.resetRecording();
    RecordingAlarmManager.delayMs = 20;

    Reply cancel = dart.call("cancelAllPendingNotifications", null);
    await(() -> RecordingAlarmManager.calls.get() >= 3);
    deliver(repeating(1));
    assertFalse("the alarm must fire during the loop", cancel.done);
    ok(cancel);

    assertEquals(ids(), alarms());
    assertEquals(ids(), pending());
  }

  @Test
  public void showRightAfterCancel_staysVisible() {
    ok(dart.schedule(1, due));
    RecordingAlarmManager.delayMs = 5;

    Reply cancel = dart.call("cancel", Map.of("id", 1));
    dart.call("show", FakeDart.notification(1, due, "alarmClock"));
    ok(cancel);

    assertNotNull(shadowOf(context.getSystemService(NotificationManager.class)).getNotification(1));
    assertEquals(ids(), alarms());
    assertEquals(ids(), pending());
  }

  /** The plugin clears its context when the engine goes away; queued work must still finish. */
  @Test
  public void engineDetachedRightAfterACall_theWorkStillFinishes() {
    scheduleAll(1, 20);
    RecordingAlarmManager.delayMs = 1;

    Reply cancel = dart.call("cancelAllPendingNotifications", null);
    Reply schedule = dart.schedule(30, due);
    dart.plugin.onDetachedFromEngine(dart.binding);
    ok(cancel);
    ok(schedule);

    dart = new FakeDart(context);
    assertEquals(ids(30), pending());
    assertEquals(ids(30), alarms());
  }

  private void scheduleAll(int firstId, int lastId) {
    Reply last = null;
    for (int id = firstId; id <= lastId; id++) last = dart.schedule(id, due);
    ok(last);
  }

  /** What a reboot does: the system forgets the alarms and the plugin's cache stays. */
  private void loseAlarms() {
    AlarmManager alarms = context.getSystemService(AlarmManager.class);
    for (ShadowAlarmManager.ScheduledAlarm alarm :
        new ArrayList<>(shadowOf(alarms).getScheduledAlarms())) {
      alarms.cancel(alarm.operation);
    }
    assertEquals(ids(), alarms());
    RecordingAlarmManager.resetRecording();
  }

  private BroadcastReceiver boot() {
    BroadcastReceiver receiver = new ScheduledNotificationBootReceiver();
    // The category keeps the intent away from the instance the manifest declares.
    IntentFilter filter = new IntentFilter(BOOT);
    filter.addCategory("test");
    context.registerReceiver(receiver, filter);
    context.sendBroadcast(new Intent(BOOT).addCategory("test"));
    shadowOf(Looper.getMainLooper()).idle();
    context.unregisterReceiver(receiver);
    return receiver;
  }

  private static boolean finished(BroadcastReceiver receiver) {
    return shadowOf(shadowOf(receiver).getOriginalPendingResult()).getFuture().isDone();
  }

  private static Map<String, Object> repeating(int id) {
    Map<String, Object> notification = FakeDart.notification(id, 0, "alarmClock");
    notification.remove("millisecondsSinceEpoch");
    notification.put("calledAt", System.currentTimeMillis());
    notification.put("repeatInterval", 1);
    return notification;
  }

  private void fire(int id) {
    deliver(FakeDart.notification(id, System.currentTimeMillis(), "alarmClock"));
  }

  private void deliver(Map<String, Object> notification) {
    NotificationDetails details = NotificationDetails.from(notification);
    new ScheduledNotificationReceiver()
        .onReceive(
            context,
            new Intent()
                .putExtra(
                    "notificationDetails",
                    FlutterLocalNotificationsPlugin.buildGson().toJson(details)));
  }

  private TreeSet<Integer> pending() {
    TreeSet<Integer> ids = new TreeSet<>();
    for (Object request : (List<?>) ok(dart.call("pendingNotificationRequests", null)).value) {
      ids.add((Integer) ((Map<?, ?>) request).get("id"));
    }
    return ids;
  }

  private TreeSet<Integer> alarms() {
    TreeSet<Integer> ids = new TreeSet<>();
    AlarmManager alarms = context.getSystemService(AlarmManager.class);
    for (ShadowAlarmManager.ScheduledAlarm alarm : shadowOf(alarms).getScheduledAlarms()) {
      assertTrue("alarm set twice", ids.add(shadowOf(alarm.operation).getRequestCode()));
    }
    return ids;
  }

  private static Collection<Integer> ids(Integer... ids) {
    return new TreeSet<>(Arrays.asList(ids));
  }

  private static Collection<Integer> range(int first, int last) {
    TreeSet<Integer> ids = new TreeSet<>();
    for (int id = first; id <= last; id++) ids.add(id);
    return ids;
  }

  private static Reply ok(Reply reply) {
    await(() -> reply.done);
    assertNull(reply.errorCode);
    assertTrue("replied off the main thread", reply.onMainThread);
    return reply;
  }

  private static void await(BooleanSupplier condition) {
    long deadline = System.nanoTime() + 30_000_000_000L;
    while (!condition.getAsBoolean()) {
      assertFalse("timed out", System.nanoTime() > deadline);
      shadowOf(Looper.getMainLooper()).idle();
      Thread.yield();
    }
  }
}
