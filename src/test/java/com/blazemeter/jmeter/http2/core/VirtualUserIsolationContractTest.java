package com.blazemeter.jmeter.http2.core;

import static com.blazemeter.jmeter.http2.core.ServerBuilder.HOST_NAME;
import static com.blazemeter.jmeter.http2.core.ServerBuilder.KEYSTORE_PASSWORD;
import static org.assertj.core.api.Assertions.assertThat;

import com.blazemeter.jmeter.http2.HTTP2TestBase;
import com.blazemeter.jmeter.http2.sampler.HTTP2Sampler;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.jmeter.engine.event.LoopIterationEvent;
import org.apache.jmeter.protocol.http.control.AuthManager;
import org.apache.jmeter.protocol.http.control.AuthManager.Mechanism;
import org.apache.jmeter.protocol.http.control.Authorization;
import org.apache.jmeter.protocol.http.control.CookieManager;
import org.apache.jmeter.protocol.http.sampler.HTTPSampleResult;
import org.apache.jmeter.protocol.http.util.HTTPConstants;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterVariables;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;

/**
 * The contract every virtual user relies on: a JMeter thread simulates one user, so nothing that
 * identifies a user to the server, or that a user has learned, may cross to another thread. Each
 * virtual user here runs on a thread of its own, as in a Thread Group, and every assertion is made
 * on what the server observed - the connection a request arrived on, the TLS session it used, the
 * cookies and credentials it carried - so the contract holds whatever the client's internals look
 * like.
 *
 * <p>The server only speaks TLS 1.2, where a resumed session presents the same session id, so a
 * session resumed from another user's handshake is visible.
 */
public class VirtualUserIsolationContractTest extends HTTP2TestBase {

  private static final long AWAIT_SECONDS = 15;
  private static final String CONN_PORT = "X-Conn-Port";
  private static final String TLS_SESSION = "X-Tls-Session";
  private static final String SEEN_COOKIE = "X-Seen-Cookie";
  private static final String SEEN_AUTH = "X-Seen-Auth";
  private static final String SECRET_COOKIE = "vu=secret";
  private static final String AUTH_USER = "user";
  private static final String AUTH_PASSWORD = "password";
  /** {@code JMeterVariables.VAR_IS_SAME_USER_KEY}, which is not public. */
  private static final String SAME_USER_VARIABLE = "__jmv_SAME_USER";

  private Server server;
  private int port;
  private final List<VirtualUser> users = new ArrayList<>();

  @Before
  public void setUp() throws Exception {
    HTTP2JettyClientTestIsolation.resetSharedClientState();
    server = startServer();
    port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
  }

  @After
  public void tearDown() throws Exception {
    for (VirtualUser user : users) {
      user.close();
    }
    if (server != null) {
      server.stop();
    }
  }

  @Test
  public void eachVirtualUserTalksOverItsOwnHttp2Connection() throws Exception {
    VirtualUser first = user("vu-1");
    VirtualUser second = user("vu-2");

    HTTPSampleResult firstRequest = first.get("/x");
    HTTPSampleResult firstAgain = first.get("/x");
    HTTPSampleResult secondRequest = second.get("/x");

    assertThat(firstRequest.getResponseHeaders()).startsWith("HTTP/2");
    assertThat(header(firstAgain, CONN_PORT))
        .as("a user keeps using its own connection")
        .isEqualTo(header(firstRequest, CONN_PORT));
    assertThat(header(secondRequest, CONN_PORT))
        .as("another user never travels on that connection")
        .isNotEqualTo(header(firstRequest, CONN_PORT));
  }

  @Test
  public void eachVirtualUserKeepsItsOwnHttp1KeepAliveConnection() throws Exception {
    VirtualUser first = user("vu-1").http1Only();
    VirtualUser second = user("vu-2").http1Only();

    HTTPSampleResult firstRequest = first.get("/x");
    HTTPSampleResult firstAgain = first.get("/x");
    HTTPSampleResult secondRequest = second.get("/x");

    assertThat(firstRequest.getResponseHeaders()).startsWith("HTTP/1.1");
    assertThat(header(firstAgain, CONN_PORT))
        .as("keep-alive: a user reuses its own connection")
        .isEqualTo(header(firstRequest, CONN_PORT));
    assertThat(header(secondRequest, CONN_PORT))
        .as("another user never reuses it")
        .isNotEqualTo(header(firstRequest, CONN_PORT));
  }

  /** HTTP/2 multiplexing is per user: a user's parallel requests share its one connection. */
  @Test
  public void parallelRequestsOfOneUserAreMultiplexedOnItsConnection() throws Exception {
    VirtualUser user = user("vu-1");

    List<HTTPSampleResult> results = user.inParallel("/slow", 3);

    assertThat(results).extracting(result -> header(result, CONN_PORT))
        .as("the three overlapping requests of one user share one HTTP/2 connection")
        .containsOnly(header(results.get(0), CONN_PORT));
  }

  @Test
  public void aVirtualUserNeverResumesAnotherUsersTlsSession() throws Exception {
    VirtualUser first = user("vu-1");
    VirtualUser second = user("vu-2");

    HTTPSampleResult firstRequest = first.get("/x");
    HTTPSampleResult secondRequest = second.get("/x");

    assertThat(header(secondRequest, TLS_SESSION))
        .as("a user's handshake must not resume the session another user negotiated")
        .isNotEqualTo(header(firstRequest, TLS_SESSION));
  }

  /**
   * "Same user on each iteration" unchecked: the next iteration is a new visitor. Its connection
   * is new, and a new visitor has no TLS session of its own to resume either. JMeter's HC4 drops
   * them on that reset ({@code HTTPHC4Impl.resetStateIfNeeded} calls
   * {@code JsseSSLManager.resetContext()}).
   */
  @Ignore("Known violation, issue #172: the new-user reset closes connections but keeps the TLS"
      + " session cache, so the next user resumes the previous user's session")
  @Test
  public void aNewUserIterationDoesNotResumeThePreviousUsersTlsSession() throws Exception {
    VirtualUser user = user("vu-1");
    HTTPSampleResult previousUser = user.get("/x");

    user.startIteration(false);
    HTTPSampleResult newUser = user.get("/x");

    assertThat(header(newUser, CONN_PORT))
        .as("a new user opens a new connection")
        .isNotEqualTo(header(previousUser, CONN_PORT));
    assertThat(header(newUser, TLS_SESSION))
        .as("a new user does not resume the previous user's TLS session")
        .isNotEqualTo(header(previousUser, TLS_SESSION));
  }

  @Test
  public void cookiesOfOneUserAreNeverSentByAnother() throws Exception {
    VirtualUser first = user("vu-1").withCookieManager();
    VirtualUser second = user("vu-2").withCookieManager();

    first.get("/set-cookie");
    HTTPSampleResult firstAgain = first.get("/x");
    HTTPSampleResult secondRequest = second.get("/x");

    assertThat(header(firstAgain, SEEN_COOKIE))
        .as("the user that received the cookie sends it back")
        .contains(SECRET_COOKIE);
    assertThat(header(secondRequest, SEEN_COOKIE))
        .as("another user never sends it")
        .doesNotContain(SECRET_COOKIE);
  }

  @Test
  public void credentialsOfOneUserAreNeverSentByAnother() throws Exception {
    VirtualUser authenticated = user("vu-1").withBasicAuth();
    VirtualUser anonymous = user("vu-2");

    HTTPSampleResult authenticatedRequest = authenticated.get("/auth");
    HTTPSampleResult anonymousRequest = anonymous.get("/auth");

    assertThat(authenticatedRequest.getResponseCode()).isEqualTo("200");
    assertThat(anonymousRequest.getResponseCode())
        .as("a user without credentials is challenged, not let in on another user's")
        .isEqualTo("401");
    assertThat(header(anonymousRequest, SEEN_AUTH)).isEqualTo("no");
  }

  /**
   * What a user learns about an origin - here that it offers HTTP/3 through {@code Alt-Svc} - is
   * that user's knowledge. A new user arriving at the site has not seen the header yet, so it must
   * not act on it.
   */
  @Ignore("Known violation, issue #188: the Alt-Svc, HTTP/1.1-only and h2c caches are"
      + " process-wide, so what one user learns about an origin is used by every user")
  @Test
  public void protocolKnowledgeLearnedByOneUserIsNotUsedByAnother() throws Exception {
    VirtualUser learner = user("vu-1");
    VirtualUser newcomer = user("vu-2");
    newcomer.get("/x");

    learner.get("/alt-svc");

    URI origin = URI.create("https://" + HOST_NAME + ":" + port + "/x");
    assertThat(learner.wouldAttemptHttp3(origin))
        .as("the user that saw Alt-Svc may try HTTP/3")
        .isTrue();
    assertThat(newcomer.wouldAttemptHttp3(origin))
        .as("a user that never saw Alt-Svc must not")
        .isFalse();
  }

  private VirtualUser user(String name) throws Exception {
    VirtualUser user = new VirtualUser(name, port);
    users.add(user);
    return user;
  }

  private static String header(SampleResult result, String name) {
    for (String line : result.getResponseHeaders().split("\n")) {
      int colon = line.indexOf(':');
      if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
        return line.substring(colon + 1).trim();
      }
    }
    return null;
  }

  private Server startServer() throws Exception {
    Server jetty = new Server();
    HttpConfiguration config = new HttpConfiguration();
    SecureRequestCustomizer secure = new SecureRequestCustomizer();
    secure.setSniHostCheck(false);
    config.addCustomizer(secure);
    HttpConnectionFactory http1 = new HttpConnectionFactory(config);
    HTTP2ServerConnectionFactory http2 = new HTTP2ServerConnectionFactory(config);
    ALPNServerConnectionFactory alpn = new ALPNServerConnectionFactory();
    alpn.setDefaultProtocol(http1.getProtocol());
    SslContextFactory.Server ssl = new SslContextFactory.Server();
    ssl.setKeyStorePath(new File(getClass().getResource("keystore.p12").toURI()).getPath());
    ssl.setKeyStorePassword(KEYSTORE_PASSWORD);
    ssl.setKeyStoreType("PKCS12");
    ssl.setSniRequired(false);
    ssl.setIncludeProtocols("TLSv1.2");
    ServerConnector connector = new ServerConnector(jetty,
        new SslConnectionFactory(ssl, alpn.getProtocol()), alpn, http2, http1);
    jetty.addConnector(connector);
    jetty.setHandler(new ObservingHandler());
    jetty.start();
    return jetty;
  }

  /** Answers with what it saw of the request: connection, TLS session, cookie, credentials. */
  private static final class ObservingHandler extends Handler.Abstract {

    @Override
    public boolean handle(Request request, Response response, Callback callback) {
      String path = Request.getPathInContext(request);
      InetSocketAddress remote =
          (InetSocketAddress) request.getConnectionMetaData().getRemoteSocketAddress();
      EndPoint.SslSessionData tls =
          (EndPoint.SslSessionData) request.getAttribute(EndPoint.SslSessionData.ATTRIBUTE);
      String cookie = request.getHeaders().get(HttpHeader.COOKIE);
      String authorization = request.getHeaders().get(HttpHeader.AUTHORIZATION);
      response.getHeaders().put(CONN_PORT, String.valueOf(remote.getPort()));
      response.getHeaders().put(TLS_SESSION, tls == null ? "-" : tls.sslSessionId());
      response.getHeaders().put(SEEN_COOKIE, cookie == null ? "-" : cookie);
      response.getHeaders().put(SEEN_AUTH, authorization == null ? "no" : "yes");
      response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain");
      if ("/set-cookie".equals(path)) {
        response.getHeaders().add(HttpHeader.SET_COOKIE, SECRET_COOKIE + "; Path=/");
      } else if ("/alt-svc".equals(path)) {
        response.getHeaders().put(HttpHeader.ALT_SVC, "h3=\":" + remote.getPort() + "\"");
      } else if ("/auth".equals(path) && !isExpectedBasic(authorization)) {
        response.setStatus(401);
        response.getHeaders().put(HttpHeader.WWW_AUTHENTICATE, "Basic realm=\"contract\"");
        response.write(true, ByteBuffer.wrap("denied".getBytes(StandardCharsets.UTF_8)),
            callback);
        return true;
      }
      Runnable answer = () -> {
        response.setStatus(200);
        response.write(true, ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8)), callback);
      };
      if ("/slow".equals(path)) {
        request.getComponents().getScheduler().schedule(answer, 300, TimeUnit.MILLISECONDS);
      } else {
        answer.run();
      }
      return true;
    }

    private static boolean isExpectedBasic(String authorization) {
      String expected = "Basic " + Base64.getEncoder().encodeToString(
          (AUTH_USER + ":" + AUTH_PASSWORD).getBytes(StandardCharsets.UTF_8));
      return expected.equals(authorization);
    }
  }

  /** One simulated user: its samplers always run on its own thread, as in a Thread Group. */
  private static final class VirtualUser implements AutoCloseable {

    private final ExecutorService thread;
    private final int port;
    private final List<HTTP2Sampler> samplers = new ArrayList<>();
    private boolean http1Only;
    private CookieManager cookieManager;
    private AuthManager authManager;

    private VirtualUser(String name, int port) throws Exception {
      this.port = port;
      this.thread = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, name));
      on(() -> {
        JMeterVariables variables = new JMeterVariables();
        variables.putObject(SAME_USER_VARIABLE, true);
        JMeterContextService.getContext().setVariables(variables);
        return null;
      });
    }

    private VirtualUser http1Only() {
      http1Only = true;
      return this;
    }

    private VirtualUser withCookieManager() throws Exception {
      cookieManager = on(() -> {
        CookieManager manager = new CookieManager();
        manager.testStarted(HOST_NAME);
        return manager;
      });
      return this;
    }

    private VirtualUser withBasicAuth() throws Exception {
      Authorization authorization = new Authorization();
      authorization.setURL(new URL(HTTPConstants.PROTOCOL_HTTPS, HOST_NAME, port, "/auth")
          .toString());
      authorization.setUser(AUTH_USER);
      authorization.setPass(AUTH_PASSWORD);
      authorization.setRealm("contract");
      authorization.setMechanism(Mechanism.BASIC);
      authManager = new AuthManager();
      authManager.addAuth(authorization);
      return this;
    }

    private HTTPSampleResult get(String path) throws Exception {
      return on(() -> {
        HTTPSampleResult result = (HTTPSampleResult) newSampler(path).sample();
        assertThat(result).as("sample %s", path).isNotNull();
        return result;
      });
    }

    /** Sends {@code count} async requests before collecting any, so they overlap on the wire. */
    private List<HTTPSampleResult> inParallel(String path, int count) throws Exception {
      return on(() -> {
        List<HTTP2Sampler> parallel = new ArrayList<>();
        for (int i = 0; i < count; i++) {
          HTTP2Sampler sampler = newSampler(path);
          sampler.setSyncRequest(false);
          assertThat(sampler.sample()).as("dispatch %d", i).isNull();
          parallel.add(sampler);
        }
        List<HTTPSampleResult> results = new ArrayList<>();
        for (HTTP2Sampler sampler : parallel) {
          HTTPSampleResult result = (HTTPSampleResult) sampler.sample();
          assertThat(result.isSuccessful()).as(result.getResponseMessage()).isTrue();
          results.add(result);
        }
        return results;
      });
    }

    private void startIteration(boolean sameUser) throws Exception {
      on(() -> {
        JMeterVariables variables = JMeterContextService.getContext().getVariables();
        variables.putObject(SAME_USER_VARIABLE, sameUser);
        for (HTTP2Sampler sampler : samplers) {
          sampler.iterationStart(new LoopIterationEvent(null, 1));
        }
        return null;
      });
    }

    /** Whether this user's client would attempt HTTP/3 on {@code origin} for a new request. */
    private boolean wouldAttemptHttp3(URI origin) throws Exception {
      return on(() -> {
        Collection<HTTP2JettyClient> clients = threadClients();
        assertThat(clients).as("clients of %s", Thread.currentThread().getName()).hasSize(1);
        Method method = HTTP2JettyClient.class.getDeclaredMethod(
            "shouldAttemptHttp3", URI.class, boolean.class);
        method.setAccessible(true);
        return (Boolean) method.invoke(clients.iterator().next(), origin, false);
      });
    }

    private HTTP2Sampler newSampler(String path) {
      HTTP2Sampler sampler = new HTTP2Sampler();
      sampler.setMethod(HTTPConstants.GET);
      sampler.setProtocol(HTTPConstants.PROTOCOL_HTTPS);
      sampler.setDomain(HOST_NAME);
      sampler.setPort(port);
      sampler.setPath(path);
      // Checked by default in the sampler's editor; a sampler built in code starts without it.
      sampler.setUseKeepAlive(true);
      sampler.setConnectTimeout(String.valueOf(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS)));
      sampler.setResponseTimeout(String.valueOf(TimeUnit.SECONDS.toMillis(AWAIT_SECONDS)));
      if (http1Only) {
        sampler.setEnableHttp2(false);
        sampler.setEnableHttp3(false);
      }
      if (cookieManager != null) {
        sampler.setCookieManager(cookieManager);
      }
      if (authManager != null) {
        sampler.setAuthManager(authManager);
      }
      samplers.add(sampler);
      return sampler;
    }

    private <T> T on(Callable<T> work) throws Exception {
      return thread.submit(work).get(AWAIT_SECONDS * 2, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
      try {
        on(() -> {
          for (HTTP2Sampler sampler : samplers) {
            sampler.threadFinished();
          }
          return null;
        });
      } finally {
        thread.shutdownNow();
      }
    }

    @SuppressWarnings("unchecked")
    private static Collection<HTTP2JettyClient> threadClients() throws Exception {
      Field field = HTTP2Sampler.class.getDeclaredField("CONNECTIONS");
      field.setAccessible(true);
      ThreadLocal<Map<?, HTTP2JettyClient>> connections =
          (ThreadLocal<Map<?, HTTP2JettyClient>>) field.get(null);
      return new ArrayList<>(connections.get().values());
    }
  }
}
