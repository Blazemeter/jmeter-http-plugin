package com.blazemeter.jmeter.http2.core;

import static com.blazemeter.jmeter.http2.core.ServerBuilder.HOST_NAME;
import static com.blazemeter.jmeter.http2.core.ServerBuilder.SERVER_PATH_200;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.blazemeter.jmeter.http2.HTTP2TestBase;
import com.blazemeter.jmeter.http2.core.ServerBuilder.TeardownableServer;
import com.blazemeter.jmeter.http2.sampler.HTTP2Sampler;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.jmeter.protocol.http.util.HTTPConstants;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.util.JMeterUtils;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Issue #169: a client is cached per JMeter thread per origin, and each one used to start five
 * Jetty {@code HttpClient}s with their own thread pool and scheduler, so a plan whose threads keep
 * reaching new origins grew by ~15 threads per thread and origin for the whole run. These pin the
 * three things that bound it: protocol variants start on first use, the timers are one shared
 * scheduler, and a thread releases the clients it stopped using.
 */
public class ClientResourceScalingTest extends HTTP2TestBase {

  private static final String LAZY_START = "httpJettyClient.lazyClientStart";
  private static final String SHARED_POOL = "httpJettyClient.sharedThreadPool";
  private static final String SHARED_SCHEDULER = "httpJettyClient.sharedScheduler";
  private static final String EVICTION = "httpJettyClient.clientIdleEvictionMs";
  private static final String ENABLE_HTTP3 = "httpJettyClient.enableHttp3";
  private static final String[] PROPERTIES =
      {LAZY_START, SHARED_POOL, SHARED_SCHEDULER, EVICTION, ENABLE_HTTP3};
  private static final long AWAIT_MILLIS = 10_000;

  private final Map<String, String> savedProperties = new HashMap<>();
  private final List<TeardownableServer> servers = new ArrayList<>();
  private final List<HTTP2Sampler> samplers = new ArrayList<>();
  private final List<HTTP2JettyClient> clients = new ArrayList<>();
  private Server heldResponseServer;
  private final List<Server> pageServers = new ArrayList<>();

  @Before
  public void setUp() throws Exception {
    HTTP2JettyClientTestIsolation.resetSharedClientState();
    for (String property : PROPERTIES) {
      savedProperties.put(property, JMeterUtils.getProperty(property));
      JMeterUtils.getJMeterProperties().remove(property);
    }
  }

  @After
  public void tearDown() throws Exception {
    for (HTTP2Sampler sampler : samplers) {
      sampler.threadFinished();
    }
    for (HTTP2JettyClient client : clients) {
      client.stop();
    }
    for (TeardownableServer server : servers) {
      server.stop();
    }
    if (heldResponseServer != null) {
      heldResponseServer.stop();
    }
    for (Server pageServer : pageServers) {
      pageServer.stop();
    }
    for (Map.Entry<String, String> saved : savedProperties.entrySet()) {
      if (saved.getValue() == null) {
        JMeterUtils.getJMeterProperties().remove(saved.getKey());
      } else {
        JMeterUtils.setProperty(saved.getKey(), saved.getValue());
      }
    }
    awaitEvictedClientsStopped();
  }

  @Test
  public void onlyTheProtocolVariantThatServesTheRequestIsStarted() throws Exception {
    HTTP2Sampler sampler = httpsSampler(startHttp2Server());

    assertSuccessful(sampler.sample());

    HTTP2JettyClient client = onlyClientOf();
    assertThat(client.getStartedClientCount())
        .as("an HTTPS sample needs the no-HTTP/3 client and the main client that owns the "
            + "connector they share, not the five a client carries")
        .isBetween(1, 2);
  }

  /**
   * HTTPS traffic starts the no-HTTP/3 client first, and the HTTP/3-capable one only once an origin
   * advertises HTTP/3. The two share the main connector, so the HTTP/3-capable client has to be
   * able to start after the other one did.
   */
  @Test
  public void theHttp3CapableClientStartsAfterTheNoHttp3ClientServedTraffic() throws Exception {
    JMeterUtils.setProperty(ENABLE_HTTP3, "true");
    HTTP2Sampler sampler = httpsSampler(startHttp2Server());
    assertSuccessful(sampler.sample());
    HTTP2JettyClient client = onlyClientOf();

    Object http3Capable = field(client, "httpClient");
    java.lang.reflect.Method startedOrFail = HTTP2JettyClient.class.getDeclaredMethod(
        "startedOrFail", org.eclipse.jetty.client.HttpClient.class);
    startedOrFail.setAccessible(true);
    startedOrFail.invoke(client, http3Capable);

    assertThat(((org.eclipse.jetty.client.HttpClient) http3Capable).isStarted()).isTrue();
    assertSuccessful(sampler.sample());
  }

  private static Object field(HTTP2JettyClient client, String name) throws Exception {
    Field field = HTTP2JettyClient.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(client);
  }

  @Test
  public void startLeavesEveryVariantStoppedUntilARequestNeedsIt() throws Exception {
    HTTP2JettyClient client = newClient();

    client.start();

    assertThat(client.getStartedClientCount()).isZero();
  }

  @Test
  public void eagerStartStartsEveryVariantAndStopStopsThem() throws Exception {
    JMeterUtils.setProperty(LAZY_START, "false");
    JMeterUtils.setProperty(ENABLE_HTTP3, "true");
    HTTP2JettyClient client = newClient();

    client.start();
    assertThat(client.getStartedClientCount())
        .as("main, no-HTTP/3, HTTP/1.1-only, h2c and h2c-upgrade")
        .isEqualTo(5);

    client.stop();
    assertThat(client.getStartedClientCount()).isZero();
  }

  @Test
  public void everyClientTakesTheSharedSchedulerOnceAndGivesItBackOnStop() throws Exception {
    int before = HTTP2JettyClient.getSharedSchedulerUsers();
    HTTP2JettyClient first = newClient();
    HTTP2JettyClient second = newClient();
    first.start();
    second.start();
    second.start();
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers())
        .as("one use per client, however many connectors it builds or times it starts")
        .isEqualTo(before + 2);

    first.stop();
    first.stop();
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers())
        .as("stopping a client twice gives the scheduler back once")
        .isEqualTo(before + 1);

    second.stop();
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers()).isEqualTo(before);
  }

  @Test
  public void noSchedulerIsSharedWhenTheSharedSchedulerIsOff() throws Exception {
    JMeterUtils.setProperty(SHARED_SCHEDULER, "false");
    int before = HTTP2JettyClient.getSharedSchedulerUsers();

    newClient().start();

    assertThat(HTTP2JettyClient.getSharedSchedulerUsers()).isEqualTo(before);
  }

  /**
   * A constructor that throws (HTTP/3 support that cannot load, for one) hands the caller no client
   * to stop. So building a client takes nothing that only stop() gives back: the scheduler use is
   * taken by start().
   */
  @Test
  public void buildingAClientTakesNoSchedulerUseUntilItStarts() throws Exception {
    int before = HTTP2JettyClient.getSharedSchedulerUsers();

    HTTP2JettyClient client = newClient();
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers()).isEqualTo(before);

    client.start();
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers()).isEqualTo(before + 1);
  }

  /**
   * Clients start and stop protocol variants from many JMeter threads at once. Whatever the order
   * they reach the pool in, its ceiling ends at the worker threads plus the selectors the running
   * connectors hold - a count read before the pool's lock could be applied after a newer one.
   */
  @Test
  public void sharedPoolCeilingCoversTheSelectorsAfterConcurrentStartsAndStops()
      throws Exception {
    JMeterUtils.setProperty(SHARED_POOL, "true");
    int threads = 16;
    List<HTTP2JettyClient> concurrent = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      HTTP2JettyClient client = newClient();
      client.start();
      concurrent.add(client);
    }
    java.lang.reflect.Method startedOrFail = HTTP2JettyClient.class.getDeclaredMethod(
        "startedOrFail", org.eclipse.jetty.client.HttpClient.class);
    startedOrFail.setAccessible(true);

    runAtOnce(concurrent,
        client -> startedOrFail.invoke(client, field(client, "httpClientHttp1Only")));
    assertThat(HTTP2JettyClient.getSharedPoolSelectors()).isGreaterThanOrEqualTo(threads);
    assertSharedPoolCeilingCoversSelectors();

    runAtOnce(concurrent.subList(0, threads / 2), HTTP2JettyClient::stop);
    assertSharedPoolCeilingCoversSelectors();
  }

  /**
   * Eviction stops clients on the reaper while other JMeter threads build new ones. A client that
   * registers as the last one stops must still find the Happy Eyeballs executors running for as
   * long as it is registered: checking for them and counting the client used to happen apart from
   * the last user's shutdown, so a new client could count itself against executors being shut
   * down and fail its first HTTP/3 race on a missing or shut-down executor.
   */
  @Test
  public void aRegisteredClientAlwaysFindsTheHappyEyeballsExecutors() throws Exception {
    int before = HTTP2JettyClient.getHappyEyeballsUsers();
    int threads = 16;
    int rounds = 100;
    List<HTTP2JettyClient> perThread = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      perThread.add(newClient());
    }
    AtomicInteger missing = new AtomicInteger();
    // Each thread starts and stops its own client over and over: every stop that leaves no user
    // shuts the executors down, while the other threads keep registering.
    runAtOnce(perThread, client -> {
      for (int round = 0; round < rounds; round++) {
        client.start();
        if (!HTTP2JettyClient.happyEyeballsExecutorsAvailable()) {
          missing.incrementAndGet();
        }
        client.stop();
      }
    });

    assertThat(missing.get()).as("starts that found no running executors while registered")
        .isZero();
    assertThat(HTTP2JettyClient.getHappyEyeballsUsers()).isEqualTo(before);
  }

  private interface ClientAction {
    void run(HTTP2JettyClient client) throws Exception;
  }

  private static void runAtOnce(List<HTTP2JettyClient> targets, ClientAction action)
      throws Exception {
    java.util.concurrent.CyclicBarrier barrier =
        new java.util.concurrent.CyclicBarrier(targets.size());
    List<CompletableFuture<Void>> runs = new ArrayList<>();
    for (HTTP2JettyClient target : targets) {
      runs.add(CompletableFuture.runAsync(() -> {
        try {
          barrier.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
          action.run(target);
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }, runnable -> new Thread(runnable, "scaling-test-concurrent").start()));
    }
    CompletableFuture.allOf(runs.toArray(new CompletableFuture[0]))
        .get(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
  }

  private static void assertSharedPoolCeilingCoversSelectors() {
    assertThat(HTTP2JettyClient.getSharedPoolMaxThreads())
        .as("worker threads plus the selectors of the running connectors")
        .isEqualTo(HTTP2JettyClient.getSharedPoolWorkerThreads()
            + HTTP2JettyClient.getSharedPoolSelectors());
  }

  /**
   * The shared pool used to give every connector Jetty's default selector count and keep a fixed
   * maximum, so the selectors alone used it up and no further client could start ("Insufficient
   * configured threads"). Each started variant now holds one selector, accounted for on top of the
   * worker threads, and gives it back when it stops.
   */
  @Test
  public void sharedPoolSelectorsFollowTheStartedVariants() throws Exception {
    JMeterUtils.setProperty(SHARED_POOL, "true");
    int before = HTTP2JettyClient.getSharedPoolSelectors();
    HTTP2Sampler sampler = httpsSampler(startHttp2Server());

    assertSuccessful(sampler.sample());
    assertThat(HTTP2JettyClient.getSharedPoolSelectors())
        .as("the selectors of the connectors the sample started are accounted for")
        .isGreaterThan(before);

    sampler.threadFinished();
    samplers.remove(sampler);
    assertThat(HTTP2JettyClient.getSharedPoolSelectors()).isEqualTo(before);
  }

  @Test
  public void sharedPoolServesMoreClientsThanItsWorkerThreads() throws Exception {
    JMeterUtils.setProperty(SHARED_POOL, "true");
    JMeterUtils.setProperty("httpJettyClient.sharedMaxThreads", "8");
    // The shared pool only grows: one an earlier test built with 500 workers would serve these 12
    // clients whatever the selectors took, and the test would prove nothing. Start from a new one.
    HTTP2JettyClient.detachSharedThreadPool();
    try {
      int port = startHttp2Server();
      for (int i = 0; i < 12; i++) {
        HTTP2Sampler sampler = httpsSampler(port);
        // A distinct origin per sampler: the same server reached through another host alias.
        sampler.setDomain(i % 2 == 0 ? HOST_NAME : "127.0.0.1");
        sampler.setPath(SERVER_PATH_200 + "?client=" + i);
        sampler.setProperty("HTTP2Sampler.happyEyeballsDelayMs", String.valueOf(250 + i));
        assertSuccessful(sampler.sample());
        assertThat(HTTP2JettyClient.getSharedPoolWorkerThreads())
            .as("the pool these clients share keeps 8 worker threads")
            .isEqualTo(8);
      }
    } finally {
      JMeterUtils.getJMeterProperties().remove("httpJettyClient.sharedMaxThreads");
      // The next test gets a pool sized by its own settings, not this small one.
      HTTP2JettyClient.detachSharedThreadPool();
    }
  }

  /**
   * {@code maxThreads} sized each client's own pool before the shared pool was the default. A
   * configuration that set it for that keeps that meaning: it never caps the one pool every JMeter
   * thread shares, which gets its own setting, 500 by default. Only a configuration that turned the
   * shared pool on itself, when {@code maxThreads} was what sized it, keeps sizing it so.
   */
  @Test
  public void maxThreadsSetForEachClientDoesNotCapTheSharedPool() throws Exception {
    JMeterUtils.setProperty("httpJettyClient.maxThreads", "10");
    try {
      HTTP2JettyClient.detachSharedThreadPool();
      newClient();
      assertThat(HTTP2JettyClient.getSharedPoolWorkerThreads())
          .as("maxThreads alone, as set for the pool of each client")
          .isEqualTo(500);

      JMeterUtils.setProperty(SHARED_POOL, "true");
      HTTP2JettyClient.detachSharedThreadPool();
      newClient();
      assertThat(HTTP2JettyClient.getSharedPoolWorkerThreads())
          .as("maxThreads with the shared pool turned on by the configuration itself")
          .isEqualTo(10);

      JMeterUtils.setProperty("httpJettyClient.sharedMaxThreads", "20");
      HTTP2JettyClient.detachSharedThreadPool();
      newClient();
      assertThat(HTTP2JettyClient.getSharedPoolWorkerThreads()).as("sharedMaxThreads wins")
          .isEqualTo(20);
    } finally {
      JMeterUtils.getJMeterProperties().remove("httpJettyClient.maxThreads");
      JMeterUtils.getJMeterProperties().remove("httpJettyClient.sharedMaxThreads");
      HTTP2JettyClient.detachSharedThreadPool();
    }
  }

  /**
   * A protocol variant whose start throws is left FAILED by Jetty, which is not running but not
   * stopped either. The cleanup after the failure, and a later stop of the whole client, used to
   * skip it for not running; it is stopped instead, so it ends STOPPED.
   */
  @Test
  public void aVariantThatFailsToStartEndsStopped() throws Exception {
    HTTP2JettyClient client = newClient();
    client.start();
    org.eclipse.jetty.client.HttpClient http1Only =
        (org.eclipse.jetty.client.HttpClient) field(client, "httpClientHttp1Only");
    // No such TLS protocol: the SSL context factory, and so the variant, fails to start.
    http1Only.getSslContextFactory().setProtocol("NO-SUCH-TLS-PROTOCOL");
    java.lang.reflect.Method startedOrFail = HTTP2JettyClient.class.getDeclaredMethod(
        "startedOrFail", org.eclipse.jetty.client.HttpClient.class);
    startedOrFail.setAccessible(true);

    assertThatThrownBy(() -> startedOrFail.invoke(client, http1Only))
        .isInstanceOf(java.lang.reflect.InvocationTargetException.class);

    assertThat(http1Only.getState()).isEqualTo("STOPPED");
    assertThat(client.getStartedClientCount()).isZero();
  }

  @Test
  public void aClientLeftUnusedIsStoppedAndBuiltAgainWhenNeeded() throws Exception {
    JMeterUtils.setProperty(EVICTION, "100");
    HTTP2Sampler first = httpsSampler(startHttp2Server());
    HTTP2Sampler second = httpsSampler(startHttp2Server());
    assertSuccessful(first.sample());
    HTTP2JettyClient firstClient = onlyClientOf();
    assertSuccessful(second.sample());

    Thread.sleep(250);
    assertSuccessful(second.sample());

    assertThat(threadClients()).as("the first origin's client went unused past the period")
        .doesNotContain(firstClient)
        .hasSize(1);
    awaitStopped(firstClient);

    assertSuccessful(first.sample());
    assertThat(threadClients()).as("the evicted origin gets a client again when it is needed")
        .hasSize(2);
  }

  /**
   * An evicted client waits in the reaper's queue, still running, until its stop comes up. The end
   * of a test waits for those stops, so no evicted client outlives the test - in the GUI, JMeter
   * stays up between runs. A busy reaper stands in for a queue of slow stops.
   */
  @Test
  public void theEndOfATestWaitsForEvictedClientsToStop() throws Exception {
    JMeterUtils.setProperty(EVICTION, "100");
    HTTP2Sampler first = httpsSampler(startHttp2Server());
    HTTP2Sampler second = httpsSampler(startHttp2Server());
    assertSuccessful(first.sample());
    HTTP2JettyClient firstClient = onlyClientOf();
    assertSuccessful(second.sample());
    second.testStarted();
    // Busy until the test lets it go, not for a fixed time: on a loaded agent, a fixed delay could
    // run out before the check below and let the reaper stop the client too early.
    CountDownLatch reaperBusy = new CountDownLatch(1);
    CountDownLatch releaseReaper = new CountDownLatch(1);
    clientReaper().execute(() -> {
      reaperBusy.countDown();
      try {
        releaseReaper.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      assertThat(reaperBusy.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();

      Thread.sleep(250);
      assertSuccessful(second.sample());
      assertThat(threadClients()).as("evicted").doesNotContain(firstClient);
      assertThat(firstClient.getStartedClientCount()).as("its stop waits behind the busy reaper")
          .isPositive();
    } finally {
      // The slow stops ahead of it finish while the end of the test waits.
      CompletableFuture.runAsync(() -> {
        try {
          Thread.sleep(300);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        releaseReaper.countDown();
      });
    }

    second.testEnded();

    assertThat(firstClient.getStartedClientCount()).as("stopped by the time the test ended")
        .isZero();
  }

  /**
   * One reaper stops the clients every JMeter thread evicts. When it falls behind, the stops
   * waiting for it stay at a limit: past it, the thread that evicts a client stops it itself, so
   * clients that are evicted but still running cannot pile up. A busy reaper and a limit of one
   * stand in for a reaper that cannot keep up.
   */
  @Test
  public void evictedClientsWaitingToStopNeverPassTheLimit() throws Exception {
    // Off while the clients are built: building one, with its TLS handshake, can take longer than
    // the period, and the next build would already evict the previous one.
    JMeterUtils.setProperty(EVICTION, "0");
    HTTP2Sampler first = httpsSampler(startHttp2Server());
    HTTP2Sampler second = httpsSampler(startHttp2Server());
    HTTP2Sampler third = httpsSampler(startHttp2Server());
    assertSuccessful(first.sample());
    assertSuccessful(second.sample());
    assertSuccessful(third.sample());
    List<HTTP2JettyClient> idle = new ArrayList<>(threadClients());
    CountDownLatch reaperBusy = new CountDownLatch(1);
    CountDownLatch releaseReaper = new CountDownLatch(1);
    clientReaper().execute(() -> {
      reaperBusy.countDown();
      try {
        releaseReaper.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });
    int savedMax = pendingStopsLimit(1);
    try {
      assertThat(reaperBusy.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
      JMeterUtils.setProperty(EVICTION, "100");
      Thread.sleep(250);
      assertSuccessful(third.sample());

      List<HTTP2JettyClient> evicted = new ArrayList<>(idle);
      evicted.removeAll(threadClients());
      assertThat(evicted).as("the first and second origins' clients, unused past the period")
          .hasSize(2);
      assertThat(evicted.stream().filter(c -> c.getStartedClientCount() == 0).count())
          .as("one stopped by the thread that evicted it, past the limit of one waiting stop")
          .isEqualTo(1);
      assertThat(pendingEvictedClientStops()).as("stops waiting for the busy reaper").isEqualTo(1);
    } finally {
      pendingStopsLimit(savedMax);
      releaseReaper.countDown();
    }
    awaitEvictedClientsStopped();
    assertThat(pendingEvictedClientStops()).isZero();
  }

  private static int pendingStopsLimit(int max) throws Exception {
    Field field = HTTP2Sampler.class.getDeclaredField("maxPendingEvictedClientStops");
    field.setAccessible(true);
    int previous = field.getInt(null);
    field.setInt(null, max);
    return previous;
  }

  private static int pendingEvictedClientStops() throws Exception {
    java.lang.reflect.Method pending =
        HTTP2Sampler.class.getDeclaredMethod("getPendingEvictedClientStops");
    pending.setAccessible(true);
    return (Integer) pending.invoke(null);
  }

  private static java.util.concurrent.ExecutorService clientReaper() throws Exception {
    Field field = HTTP2Sampler.class.getDeclaredField("CLIENT_REAPER");
    field.setAccessible(true);
    return (java.util.concurrent.ExecutorService) field.get(null);
  }

  @Test
  public void evictionIsOffWhenThePeriodIsZero() throws Exception {
    JMeterUtils.setProperty(EVICTION, "0");
    HTTP2Sampler first = httpsSampler(startHttp2Server());
    HTTP2Sampler second = httpsSampler(startHttp2Server());
    assertSuccessful(first.sample());
    assertSuccessful(second.sample());

    Thread.sleep(150);
    assertSuccessful(second.sample());

    assertThat(threadClients()).hasSize(2);
  }

  /**
   * An async exchange can leave the wire long before its completion turn, and collecting it may
   * still need the client that sent it (a GOAWAY retry, an HTTP/1.1 fallback, with the credentials
   * installed when it was sent). Until it is collected, eviction leaves that client alone; once it
   * is, the client is evicted like any other.
   */
  @Test
  public void aClientIsNotEvictedWhileItsAsyncExchangeWaitsToBeCollected() throws Exception {
    JMeterUtils.setProperty(EVICTION, "100");
    HTTP2Sampler async = httpsSampler(startHttp2Server());
    async.setSyncRequest(false);
    HTTP2Sampler other = httpsSampler(startHttp2Server());
    // Another client first: a thread with a single client never sweeps, so without it the check
    // below would pass whether the held client is protected or not.
    assertSuccessful(other.sample());
    HTTP2JettyClient otherClient = onlyClientOf();

    assertThat(async.sample()).as("the send turn reports nothing yet").isNull();
    HTTP2JettyClient sender = threadClients().stream().filter(c -> c != otherClient)
        .findFirst().orElseThrow(IllegalStateException::new);
    awaitResponseArrived(async);
    awaitNoExchangesInFlight(sender);
    Thread.sleep(250);
    assertSuccessful(other.sample());

    assertThat(threadClients()).as("unused past the period, but its exchange is not collected")
        .contains(sender);
    assertThat(sender.isStopped()).isFalse();
    assertSuccessful(async.sample());
    assertThat(threadClients()).as("collected by the client that sent it").contains(sender)
        .hasSize(2);

    Thread.sleep(250);
    assertSuccessful(other.sample());
    assertThat(threadClients()).as("collected, so nothing holds it any more")
        .doesNotContain(sender);
    awaitStopped(sender);
  }

  /**
   * Collecting an async exchange uses the client that sent it without going through the cache, so
   * it records that use itself. A request that takes longer than the eviction period would
   * otherwise leave the client's last use at the dispatch, and the next sweep would evict a client
   * that was used a moment ago.
   */
  @Test
  public void collectingAnAsyncExchangeCountsAsUsingItsClient() throws Exception {
    JMeterUtils.setProperty(EVICTION, "300");
    HTTP2Sampler other = httpsSampler(startHttp2Server());
    assertSuccessful(other.sample());
    HTTP2JettyClient otherClient = onlyClientOf();
    CountDownLatch requestArrived = new CountDownLatch(1);
    List<Callback> heldResponses = new ArrayList<>();
    int port = startHeldResponseServer(requestArrived, heldResponses);
    HTTP2Sampler async = new HTTP2Sampler();
    async.setMethod(HTTPConstants.GET);
    async.setProtocol("http");
    async.setDomain("localhost");
    async.setPort(port);
    async.setPath("/held");
    async.setResponseTimeout(String.valueOf(AWAIT_MILLIS));
    async.setSyncRequest(false);
    samplers.add(async);

    assertThat(async.sample()).as("the send turn reports nothing yet").isNull();
    assertThat(requestArrived.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
    HTTP2JettyClient sender = threadClients().stream().filter(c -> c != otherClient)
        .findFirst().orElseThrow(IllegalStateException::new);
    Thread.sleep(450);
    synchronized (heldResponses) {
      heldResponses.forEach(Callback::succeeded);
    }
    awaitResponseArrived(async);
    assertSuccessful(async.sample());
    assertSuccessful(other.sample());

    assertThat(threadClients()).as("its client was used by the collection a moment ago")
        .contains(sender);
  }

  /**
   * A sample counts as using its client until it ends, not only from when it began. A sample
   * longer than the eviction period would otherwise leave its client looking idle since the start,
   * and the thread's next sample, to another origin, would evict a client it had just used.
   */
  @Test
  public void aSampleLongerThanTheEvictionPeriodLeavesItsClientInUse() throws Exception {
    JMeterUtils.setProperty(EVICTION, "300");
    HTTP2Sampler other = httpsSampler(startHttp2Server());
    assertSuccessful(other.sample());
    HTTP2JettyClient otherClient = onlyClientOf();
    CountDownLatch requestArrived = new CountDownLatch(1);
    List<Callback> heldResponses = new ArrayList<>();
    int port = startHeldResponseServer(requestArrived, heldResponses);
    HTTP2Sampler slow = new HTTP2Sampler();
    slow.setMethod(HTTPConstants.GET);
    slow.setProtocol("http");
    slow.setDomain("localhost");
    slow.setPort(port);
    slow.setPath("/held");
    slow.setResponseTimeout(String.valueOf(AWAIT_MILLIS));
    samplers.add(slow);
    // Answers 450 ms after the request arrives, past the 300 ms period.
    CompletableFuture<Void> answer = CompletableFuture.runAsync(() -> {
      try {
        assertThat(requestArrived.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        Thread.sleep(450);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      synchronized (heldResponses) {
        heldResponses.forEach(Callback::succeeded);
      }
    });

    assertSuccessful(slow.sample());
    answer.get(AWAIT_MILLIS, TimeUnit.MILLISECONDS);
    HTTP2JettyClient slowClient = threadClients().stream().filter(c -> c != otherClient)
        .findFirst().orElseThrow(IllegalStateException::new);
    assertSuccessful(other.sample());

    assertThat(threadClients()).as("its client was in use until a moment ago").contains(slowClient);
  }

  /**
   * A page's embedded resources are fetched while the page's own sample is still running, and
   * each fetch can sweep the thread's clients. When they come from other origins and take longer
   * than the eviction period, the page's client must not be evicted under its own sample: it is
   * held until its result processing ends.
   */
  @Test
  public void aPageClientIsNotEvictedWhileItsEmbeddedResourcesAreFetched() throws Exception {
    JMeterUtils.setProperty(EVICTION, "300");
    int otherPort = startHttp2Server();
    HTTP2Sampler other = httpsSampler(otherPort);
    assertSuccessful(other.sample());
    CountDownLatch requestArrived = new CountDownLatch(1);
    List<Callback> heldResponses = new ArrayList<>();
    int slowPort = startHeldResponseServer(requestArrived, heldResponses);
    // A slow resource on one origin, then one on another: fetching the second sweeps the thread's
    // clients after the first took longer than the period.
    int pagePort = startPageServer("<html><body>"
        + "<img src=\"http://localhost:" + slowPort + "/held\">"
        + "<img src=\"https://" + HOST_NAME + ":" + otherPort + SERVER_PATH_200 + "\">"
        + "</body></html>");
    HTTP2Sampler page = new HTTP2Sampler();
    page.setMethod(HTTPConstants.GET);
    page.setProtocol("http");
    page.setDomain("localhost");
    page.setPort(pagePort);
    page.setPath("/page");
    page.setImageParser(true);
    page.setResponseTimeout(String.valueOf(AWAIT_MILLIS));
    samplers.add(page);
    CompletableFuture<Void> answer = CompletableFuture.runAsync(() -> {
      try {
        assertThat(requestArrived.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        Thread.sleep(450);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      synchronized (heldResponses) {
        heldResponses.forEach(Callback::succeeded);
      }
    });

    SampleResult pageResult = page.sample();
    answer.get(AWAIT_MILLIS, TimeUnit.MILLISECONDS);

    assertSuccessful(pageResult);
    assertThat(pageResult.getSubResults())
        .as("the page itself, as JMeter nests it, and its two embedded resources")
        .hasSize(3)
        .allMatch(SampleResult::isSuccessful);
    assertThat(threadClients())
        .as("the other origin's, the slow origin's and the page's own client, still cached")
        .hasSize(3);
  }

  /** A plain HTTP server that answers every request with {@code html}. */
  private int startPageServer(String html) throws Exception {
    Server pageServer = new Server();
    ServerConnector connector = new ServerConnector(pageServer);
    pageServer.addConnector(connector);
    pageServer.setHandler(new Handler.Abstract() {
      @Override
      public boolean handle(Request request, Response response, Callback callback) {
        response.setStatus(HttpStatus.OK_200);
        response.getHeaders().put(org.eclipse.jetty.http.HttpHeader.CONTENT_TYPE,
            "text/html; charset=UTF-8");
        org.eclipse.jetty.io.Content.Sink.write(response, true, html, callback);
        return true;
      }
    });
    pageServer.start();
    pageServers.add(pageServer);
    return connector.getLocalPort();
  }

  /**
   * Eviction takes a client out of its thread's cache and hands its stop to another thread. From
   * that moment it reads as stopped, and nothing - a retry still running on a Jetty thread - can
   * start one of its protocol variants, which the stop could miss and nobody would stop again.
   */
  @Test
  public void aRetiredClientStartsNoProtocolVariant() throws Exception {
    HTTP2JettyClient client = newClient();
    client.start();

    client.retire();

    assertThat(client.isStopped()).isTrue();
    java.lang.reflect.Method startedOrFail = HTTP2JettyClient.class.getDeclaredMethod(
        "startedOrFail", org.eclipse.jetty.client.HttpClient.class);
    startedOrFail.setAccessible(true);
    Object http1Only = field(client, "httpClientHttp1Only");
    assertThatThrownBy(() -> startedOrFail.invoke(client, http1Only))
        .hasRootCauseInstanceOf(IllegalStateException.class);
    assertThat(client.getStartedClientCount()).isZero();
  }

  private static void awaitResponseArrived(HTTP2Sampler sampler) throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (!sampler.getFutureResponseListener().isDone()
        && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(sampler.getFutureResponseListener().isDone()).as("the response arrived").isTrue();
  }

  /**
   * What protects an async exchange that was sent and not collected yet: while it is on the wire
   * the client reports it, and eviction leaves such a client alone.
   */
  @Test
  public void aClientWithAnExchangeOnTheWireReportsIt() throws Exception {
    CountDownLatch requestArrived = new CountDownLatch(1);
    List<Callback> heldResponses = new ArrayList<>();
    int port = startHeldResponseServer(requestArrived, heldResponses);
    HTTP2JettyClient client = newClient();
    client.start();
    HTTP2Sampler sampler = new HTTP2Sampler(() -> client);
    sampler.setMethod(HTTPConstants.GET);
    sampler.setProtocol("http");
    sampler.setDomain("localhost");
    sampler.setPort(port);
    sampler.setPath("/held");
    sampler.setResponseTimeout(String.valueOf(AWAIT_MILLIS));

    CompletableFuture<SampleResult> inFlight = CompletableFuture.supplyAsync(sampler::sample);
    assertThat(requestArrived.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
    assertThat(client.hasExchangesInFlight()).as("a request waiting for its response").isTrue();

    synchronized (heldResponses) {
      heldResponses.forEach(Callback::succeeded);
    }
    assertSuccessful(inFlight.get(AWAIT_MILLIS, TimeUnit.MILLISECONDS));
    awaitNoExchangesInFlight(client);
  }

  /**
   * A function in the URL ({@code ${__Random(...)}} in the port) gives a different value on every
   * read in JMeter 5.6. The client cache used to read the URL once to look a client up and again to
   * store the one it built, so the second value could land on a key that already had a client and
   * replace it without stopping it. Every client a thread built must be stopped when it finishes:
   * the shared scheduler's users, one per live client, come back to where they were.
   */
  @Test
  public void aUrlThatChangesOnEveryReadLeavesNoClientBehind() throws Exception {
    int before = HTTP2JettyClient.getSharedSchedulerUsers();
    HTTP2Sampler sampler = alternatingPortSampler(startHttp2Server(), startHttp2Server());

    for (int i = 0; i < 12; i++) {
      assertSuccessful(sampler.sample());
    }
    assertThat(threadClients()).as("one client per origin the URL took").hasSize(2);

    sampler.threadFinished();
    samplers.remove(sampler);
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers())
        .as("every client the thread built was stopped: none was replaced in the cache")
        .isEqualTo(before);
  }

  /**
   * The completion turn of an async sample collects the exchange with the client that sent it,
   * instead of looking a client up again from a URL that may name another origin by now.
   */
  @Test
  public void anAsyncExchangeIsCollectedByTheClientThatSentIt() throws Exception {
    HTTP2Sampler sampler = alternatingPortSampler(startHttp2Server(), startHttp2Server());
    sampler.setSyncRequest(false);

    assertThat(sampler.sample()).as("the send turn reports nothing yet").isNull();
    assertThat(threadClients()).hasSize(1);
    HTTP2JettyClient sender = threadClients().iterator().next();
    assertSuccessful(sampler.sample());

    assertThat(threadClients()).as("collecting built no other client").containsExactly(sender);
  }

  /**
   * A sampler whose URL changes between two ports from one read to the next, as a function in it
   * does. A cycle of three, not two: a sample reads the URL twice, so an even cycle would give the
   * cache lookup the same port every time.
   */
  private HTTP2Sampler alternatingPortSampler(int firstPort, int secondPort) {
    AtomicInteger reads = new AtomicInteger();
    HTTP2Sampler sampler = new HTTP2Sampler() {
      @Override
      public java.net.URL getUrl() throws java.net.MalformedURLException {
        setPort(reads.getAndIncrement() % 3 == 0 ? firstPort : secondPort);
        return super.getUrl();
      }
    };
    sampler.setMethod(HTTPConstants.GET);
    sampler.setProtocol(HTTPConstants.PROTOCOL_HTTPS);
    sampler.setDomain(HOST_NAME);
    sampler.setPort(firstPort);
    sampler.setPath(SERVER_PATH_200);
    sampler.setConnectTimeout(String.valueOf(AWAIT_MILLIS));
    sampler.setResponseTimeout(String.valueOf(AWAIT_MILLIS));
    samplers.add(sampler);
    return sampler;
  }

  private HTTP2JettyClient newClient() {
    HTTP2JettyClient client = new HTTP2JettyClient(false, "scaling-test");
    clients.add(client);
    return client;
  }

  private int startHttp2Server() throws Exception {
    TeardownableServer server =
        new ServerBuilder().withHTTP2().withALPN().withHTTP2C().withSSL().buildServer();
    server.start();
    servers.add(server);
    return ((ServerConnector) server.getConnectors()[0]).getLocalPort();
  }

  private HTTP2Sampler httpsSampler(int port) {
    HTTP2Sampler sampler = new HTTP2Sampler();
    sampler.setMethod(HTTPConstants.GET);
    sampler.setProtocol(HTTPConstants.PROTOCOL_HTTPS);
    sampler.setDomain(HOST_NAME);
    sampler.setPort(port);
    sampler.setPath(SERVER_PATH_200);
    // A starved pool shows up as a request that never completes; fail it instead of hanging.
    sampler.setConnectTimeout(String.valueOf(AWAIT_MILLIS));
    sampler.setResponseTimeout(String.valueOf(AWAIT_MILLIS));
    samplers.add(sampler);
    return sampler;
  }

  private int startHeldResponseServer(CountDownLatch requestArrived, List<Callback> held)
      throws Exception {
    heldResponseServer = new Server();
    ServerConnector connector = new ServerConnector(heldResponseServer);
    heldResponseServer.addConnector(connector);
    heldResponseServer.setHandler(new Handler.Abstract() {
      @Override
      public boolean handle(Request request, Response response, Callback callback) {
        response.setStatus(HttpStatus.OK_200);
        synchronized (held) {
          held.add(callback);
        }
        requestArrived.countDown();
        return true;
      }
    });
    heldResponseServer.start();
    return connector.getLocalPort();
  }

  private static void assertSuccessful(SampleResult result) {
    assertThat(result.isSuccessful())
        .as("sample %s: %s %s", result.getSampleLabel(), result.getResponseCode(),
            result.getResponseMessage())
        .isTrue();
  }

  private HTTP2JettyClient onlyClientOf() {
    Collection<HTTP2JettyClient> threadClients = threadClients();
    assertThat(threadClients).hasSize(1);
    return threadClients.iterator().next();
  }

  private static void awaitStopped(HTTP2JettyClient client) throws Exception {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (client.getStartedClientCount() > 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(client.getStartedClientCount()).as("the evicted client is stopped").isZero();
    // Its variants stop before it gives back the shared scheduler, Happy Eyeballs and selector
    // counts, still on the reaper: wait for the whole stop.
    awaitEvictedClientsStopped();
  }

  /**
   * Waits for every stop the reaper has queued, so the shared counts a later test reads as its
   * baseline are not still moving.
   */
  private static void awaitEvictedClientsStopped() throws Exception {
    java.lang.reflect.Method await =
        HTTP2Sampler.class.getDeclaredMethod("awaitEvictedClientsStopped", long.class);
    await.setAccessible(true);
    assertThat((Boolean) await.invoke(null, AWAIT_MILLIS)).as("the reaper finished its stops")
        .isTrue();
  }

  private static void awaitNoExchangesInFlight(HTTP2JettyClient client)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (client.hasExchangesInFlight() && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(client.hasExchangesInFlight()).as("after the response arrived").isFalse();
  }

  @SuppressWarnings("unchecked")
  private static Collection<HTTP2JettyClient> threadClients() {
    try {
      Field field = HTTP2Sampler.class.getDeclaredField("CONNECTIONS");
      field.setAccessible(true);
      ThreadLocal<Map<?, HTTP2JettyClient>> connections =
          (ThreadLocal<Map<?, HTTP2JettyClient>>) field.get(null);
      return new ArrayList<>(connections.get().values());
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Could not read the sampler's client cache", e);
    }
  }
}
