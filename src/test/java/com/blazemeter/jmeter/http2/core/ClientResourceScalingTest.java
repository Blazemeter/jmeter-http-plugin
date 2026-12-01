package com.blazemeter.jmeter.http2.core;

import static com.blazemeter.jmeter.http2.core.ServerBuilder.HOST_NAME;
import static com.blazemeter.jmeter.http2.core.ServerBuilder.SERVER_PATH_200;
import static org.assertj.core.api.Assertions.assertThat;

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
    for (Map.Entry<String, String> saved : savedProperties.entrySet()) {
      if (saved.getValue() == null) {
        JMeterUtils.getJMeterProperties().remove(saved.getKey());
      } else {
        JMeterUtils.setProperty(saved.getKey(), saved.getValue());
      }
    }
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
    assertThat(HTTP2JettyClient.getSharedSchedulerUsers())
        .as("one use per client, however many connectors it builds")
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

    newClient();

    assertThat(HTTP2JettyClient.getSharedSchedulerUsers()).isEqualTo(before);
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
    JMeterUtils.setProperty("httpJettyClient.maxThreads", "8");
    try {
      int port = startHttp2Server();
      for (int i = 0; i < 12; i++) {
        HTTP2Sampler sampler = httpsSampler(port);
        // A distinct origin per sampler: the same server reached through another host alias.
        sampler.setDomain(i % 2 == 0 ? HOST_NAME : "127.0.0.1");
        sampler.setPath(SERVER_PATH_200 + "?client=" + i);
        sampler.setProperty("HTTP2Sampler.happyEyeballsDelayMs", String.valueOf(250 + i));
        assertSuccessful(sampler.sample());
      }
    } finally {
      JMeterUtils.getJMeterProperties().remove("httpJettyClient.maxThreads");
    }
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

  private static void awaitStopped(HTTP2JettyClient client) throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MILLIS;
    while (client.getStartedClientCount() > 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(client.getStartedClientCount()).as("the evicted client is stopped").isZero();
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
