package com.blazemeter.jmeter.http2.sampler;

import static org.apache.jmeter.util.JMeterUtils.getPropDefault;

import com.blazemeter.jmeter.http2.core.HTTP2ClientProfileConfig;
import com.blazemeter.jmeter.http2.core.HTTP2FutureResponseListener;
import com.blazemeter.jmeter.http2.core.HTTP2JettyClient;
import com.blazemeter.jmeter.http2.core.HpackFailureDetector;
import com.blazemeter.jmeter.http2.core.JMeterSourceAddressResolver;
import com.blazemeter.jmeter.http2.core.JmeterHttpClientExceptionMapper;
import com.blazemeter.jmeter.http2.core.ProtocolErrorException;
import com.blazemeter.jmeter.http2.core.RequestsSentByThread;
import com.blazemeter.jmeter.http2.core.SampleClock;
import com.blazemeter.jmeter.http2.util.BzmHttpPluginProperties;
import com.blazemeter.jmeter.http2.util.Rfc9110Redirects;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.helger.commons.annotation.VisibleForTesting;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.regex.PatternSyntaxException;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.engine.event.LoopIterationEvent;
import org.apache.jmeter.engine.event.LoopIterationListener;
import org.apache.jmeter.processor.PreProcessor;
import org.apache.jmeter.protocol.http.control.DNSCacheManager;
import org.apache.jmeter.protocol.http.parser.BaseParser;
import org.apache.jmeter.protocol.http.parser.LinkExtractorParseException;
import org.apache.jmeter.protocol.http.parser.LinkExtractorParser;
import org.apache.jmeter.protocol.http.sampler.HTTPSampleResult;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase;
import org.apache.jmeter.protocol.http.util.ConversionUtils;
import org.apache.jmeter.protocol.http.util.HTTPConstants;
import org.apache.jmeter.samplers.SampleResult;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.ThreadListener;
import org.apache.jmeter.testelement.property.JMeterProperty;
import org.apache.jmeter.testelement.property.NullProperty;
import org.apache.jmeter.threads.JMeterContextService;
import org.apache.jmeter.threads.JMeterThread;
import org.apache.jmeter.threads.JMeterVariables;
import org.apache.jmeter.threads.SamplePackage;
import org.apache.jmeter.threads.TestCompiler;
import org.apache.jmeter.timers.Timer;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.util.JOrphanUtils;
import org.apache.oro.text.MalformedCachePatternException;
import org.apache.oro.text.regex.Pattern;
import org.apache.oro.text.regex.Perl5Matcher;
import org.eclipse.jetty.client.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HTTP2Sampler extends HTTPSamplerBase implements LoopIterationListener, ThreadListener {

  private static class OwnThreadLocal
      extends ThreadLocal<Map<HTTP2ClientKey, HTTP2JettyClient>> {
    @Override
    protected Map<HTTP2ClientKey, HTTP2JettyClient> initialValue() {
      return new HashMap<>();
    }
  }

  public static final String SYNC_REQUEST = "HTTP2Sampler.sync_request";
  private static final Logger LOG = LoggerFactory.getLogger(HTTP2Sampler.class);
  /*
   * Previously an InheritableThreadLocal: Jetty / Happy-Eyeballs pool threads inherited the
   * parent's map and could keep clients reachable after the JMeter thread's closeConnections().
   * Sampling must stay on the JMeter thread, so a plain ThreadLocal is enough.
   */
  private static final OwnThreadLocal CONNECTIONS = new OwnThreadLocal();

  /**
   * How long a cached client may go unused before its thread stops it ({@code <= 0} disables).
   * Defaults to the connection idle timeout: by then Jetty has already closed the client's idle
   * connections, so what eviction releases is threads and memory, not warm connections. What it
   * does drop is the client's TLS session cache and cached authentication results: a rebuilt
   * client does a full TLS handshake on its first connections.
   */
  private static final String CLIENT_IDLE_EVICTION_PROPERTY =
      "httpJettyClient.clientIdleEvictionMs";
  private static final String IDLE_TIMEOUT_PROPERTY = "httpJettyClient.idleTimeout";
  private static final long DEFAULT_CONNECTION_IDLE_TIMEOUT_MS = 60000;
  /** Upper bound between two idle sweeps of the same thread's clients. */
  private static final long MAX_EVICTION_SWEEP_INTERVAL_MS = 5000;
  /** {@link #LAST_EVICTION_SWEEP} of a thread that has not swept yet. */
  private static final long NEVER_SWEPT = Long.MIN_VALUE;
  /**
   * When each thread last swept its clients, in {@code System.nanoTime()} terms. The last sweep,
   * not the next one, so a change of the eviction period applies on the very next sample. Starts
   * as {@link #NEVER_SWEPT}, not as the time of the first read: the first read is the first sweep a
   * thread is due, often with clients already idle past the period, and it must not be skipped.
   */
  private static final ThreadLocal<long[]> LAST_EVICTION_SWEEP =
      ThreadLocal.withInitial(() -> new long[] {NEVER_SWEPT});
  /**
   * Stops evicted clients off the JMeter thread, so a sweep never adds a client's shutdown (its
   * selector closing, its connections being torn down) to the sample being taken. One daemon thread
   * created on demand and released when idle.
   */
  private static final ThreadPoolExecutor CLIENT_REAPER = newClientReaper();
  /** Stops of evicted clients handed to the reaper and not finished yet. */
  private static final java.util.concurrent.atomic.AtomicInteger PENDING_EVICTED_CLIENT_STOPS =
      new java.util.concurrent.atomic.AtomicInteger();
  private static final int DEFAULT_MAX_PENDING_EVICTED_CLIENT_STOPS = 64;
  /** See {@link #reapEvictedClient}; changed only by tests. */
  private static volatile int maxPendingEvictedClientStops =
      DEFAULT_MAX_PENDING_EVICTED_CLIENT_STOPS;
  /** How long the end of a test waits for the reaper to stop the clients evicted before it. */
  private static final long EVICTED_CLIENTS_STOP_TIMEOUT_MS = 30000;
  private static final long NO_TEST_END_WAIT_DEADLINE = Long.MIN_VALUE;
  private static final Object TEST_END_WAIT_LOCK = new Object();
  /**
   * When the end of the current test stops waiting for evicted clients, set by the first sampler
   * whose {@link #testEnded()} runs. JMeter calls it on every sampler of the plan, so the wait is
   * one budget for the test, not one per sampler: a stop that hangs must not hold the end of a plan
   * with 40 samplers for 40 times the timeout. Guarded by {@link #TEST_END_WAIT_LOCK}.
   */
  private static long testEndWaitDeadlineNanos = NO_TEST_END_WAIT_DEADLINE;

  private static final boolean IGNORE_FAILED_EMBEDDED_RESOURCES =
      getPropDefault(
          "httpsampler.ignore_failed_embedded_resources", false); // $NON-NLS-1$

  /** How often the concurrent embedded-resources drain checks a pending request for completion. */
  private static final long EMBEDDED_POLL_INTERVAL_MILLIS = 10;
  /**
   * How far before a sample's start an instant translated onto its clock can land and still be the
   * same instant: each translation reads two clocks separately and truncates both to whole
   * milliseconds (see SampleClock). Anything further back is not this request's completion.
   */
  private static final long CLOCK_TRANSLATION_TOLERANCE_MILLIS = 2;

  private static final String HTTP1_UPGRADE_PROPERTY = "HTTP2Sampler.http1_upgrade";
  private static final String PROFILE_PROPERTY = "HTTP2Sampler.profile";
  private static final String ENABLE_HTTP3_PROPERTY = "HTTP2Sampler.enableHttp3";
  private static final String ENABLE_HTTP2_PROPERTY = "HTTP2Sampler.enableHttp2";
  private static final String ENABLE_HTTP1_PROPERTY = "HTTP2Sampler.enableHttp1";
  private static final String ALPN_ENABLED_PROPERTY = "HTTP2Sampler.alpnEnabled";
  private static final String FALLBACK_ENABLED_PROPERTY = "HTTP2Sampler.fallbackEnabled";
  private static final String PROTOCOL_ERROR_FALLBACK_PROPERTY =
      "HTTP2Sampler.protocolErrorFallbackEnabled";
  private static final String ALT_SVC_CACHE_PROPERTY = "HTTP2Sampler.altSvcCacheEnabled";
  private static final String HTTP1_ONLY_CACHE_PROPERTY = "HTTP2Sampler.http1OnlyCacheEnabled";
  private static final String H2C_CACHE_PROPERTY = "HTTP2Sampler.h2cCacheEnabled";
  private static final String HTTP2_PRIOR_KNOWLEDGE_PROPERTY =
      "HTTP2Sampler.http2PriorKnowledge";
  private static final String HAPPY_EYEBALLS_DELAY_PROPERTY =
      "HTTP2Sampler.happyEyeballsDelayMs";
  private static final String HTTP3_BROKEN_COOLDOWN_PROPERTY =
      "HTTP2Sampler.http3BrokenCooldownMs";
  private static final String HTTP1_ONLY_COOLDOWN_PROPERTY =
      "HTTP2Sampler.http1OnlyCooldownMs";
  private static final String H2C_CACHE_TTL_PROPERTY = "HTTP2Sampler.h2cCacheTtlMs";
  private static final String UI_TAB_INDEX_PROPERTY = "HTTP2Sampler.uiTabIndex";
  private static final String H2C_UPGRADE_DEFAULT_PROPERTY = "httpJettyClient.h2cUpgradeEnabled";
  // Derive the mapping of content types to parsers
  private static final Map<String, String> PARSERS_FOR_CONTENT_TYPE = new ConcurrentHashMap<>();
  private static final String USER_AGENT = "User-Agent"; // $NON-NLS-1$
  private static final boolean USE_JAVA_REGEX = !getPropDefault(
      "jmeter.regex.engine", "oro").equalsIgnoreCase("oro");
  /**
   * Same property, name and default as JMeter's own HttpClient4 sampler: when the Thread Group
   * simulates a new visitor on each iteration, the connections are closed so the next iteration
   * opens a new one. Read once, as the core sampler does.
   */
  private static final boolean RESET_STATE_ON_THREAD_GROUP_ITERATION =
      getPropDefault("httpclient.reset_state_on_thread_group_iteration", true);

  private final transient Callable<HTTP2JettyClient> clientFactory;
  private final boolean dumpAtThreadEnd =
      BzmHttpPluginProperties.getPropDefault("httpJettyClient.DumpAtThreadEnd", false);
  private boolean syncRequest = true;
  private HTTP2FutureResponseListener asyncListener;
  /**
   * The client that sent the exchange {@link #asyncListener} waits for. The completion turn and its
   * fallbacks use it instead of asking the factory again: with a function in the URL a second
   * lookup resolves another origin and builds another client, so the exchange would be collected,
   * and retried, by a client that never sent it.
   */
  private transient HTTP2JettyClient asyncClient;
  private int maxBufferSize;
  private int requestTimeout;
  private HTTPSampleResult result;
  /**
   * Frame depth captured when an async request is dispatched, so the completion turn can call
   * {@link #sample(URL, String, boolean, int)} with the same depth JMeter's {@code ASyncSample}
   * passes instead of resetting to 0 via public {@link #sample()}.
   */
  private int pendingCompletionDepth;
  private transient List<PreProcessor> suppressedPreProcessors;
  private transient List<Timer> suppressedTimers;
  private transient SamplePackage suppressedSamplePackage;
  private transient boolean profileInferenceWarningLogged;

  public HTTP2Sampler() {
    clientFactory = this::getClient;
    initializeDefaults();
  }

  @VisibleForTesting
  public HTTP2Sampler(Callable<HTTP2JettyClient> clientFactory) {
    this.clientFactory = clientFactory;
    initializeDefaults();
  }

  private void initializeDefaults() {
    setName("bzm - HTTP Sampler");
    setMethod(HTTPConstants.GET);
    setArguments(new Arguments());
    this.syncRequest = getPropertyAsBoolean(SYNC_REQUEST, true);
  }

  public void setSyncRequest(boolean sync) {
    this.syncRequest = sync;
  }

  @VisibleForTesting
  public boolean isSyncRequest() {
    return this.syncRequest;
  }

  public HTTP2FutureResponseListener getFutureResponseListener() {
    return asyncListener;
  }

  @VisibleForTesting
  public void setFutureResponseListener(HTTP2FutureResponseListener listener) {
    this.asyncListener = listener;
  }

  public void setHttp1UpgradeEnabled(boolean http1UpgradeSelected) {
    setProperty(HTTP1_UPGRADE_PROPERTY, http1UpgradeSelected);
  }

  public boolean isHttp1UpgradeEnabled() {
    return getPropertyAsBoolean(HTTP1_UPGRADE_PROPERTY,
        BzmHttpPluginProperties.getPropDefault(H2C_UPGRADE_DEFAULT_PROPERTY, false));
  }

  @Override
  public boolean isConcurrentDwn() {
    // Match JMeter: concurrent download is off unless explicitly enabled.
    return getPropertyAsBoolean(CONCURRENT_DWN, false);
  }

  public void setProfile(String profile) {
    setProperty(PROFILE_PROPERTY, profile);
  }

  public String getProfile() {
    JMeterProperty property = getProperty(PROFILE_PROPERTY);
    if (property == null || property instanceof NullProperty) {
      boolean http1UpgradeEnabled = isHttp1UpgradeEnabled();
      if (http1UpgradeEnabled && !profileInferenceWarningLogged) {
        LOG.warn(
            "Profile not set; inferring 'legacy' because HTTP/1 upgrade is enabled. "
                + "Consider setting Profile explicitly (Client Behavior panel) to avoid "
                + "ambiguity.");
        profileInferenceWarningLogged = true;
      }
      return http1UpgradeEnabled ? "legacy" : "browser-like";
    }
    String value = property.getStringValue();
    return value == null || value.trim().isEmpty() ? "browser-like" : value.trim();
  }

  public void setUiTabIndex(int index) {
    setProperty(UI_TAB_INDEX_PROPERTY, index);
  }

  public int getUiTabIndex() {
    return getPropertyAsInt(UI_TAB_INDEX_PROPERTY, 0);
  }

  public void setEnableHttp3(Boolean enabled) {
    setOptionalBoolean(ENABLE_HTTP3_PROPERTY, enabled);
  }

  public Boolean getEnableHttp3() {
    return getOptionalBoolean(ENABLE_HTTP3_PROPERTY);
  }

  public void setEnableHttp2(Boolean enabled) {
    setOptionalBoolean(ENABLE_HTTP2_PROPERTY, enabled);
  }

  public Boolean getEnableHttp2() {
    return getOptionalBoolean(ENABLE_HTTP2_PROPERTY);
  }

  public void setEnableHttp1(Boolean enabled) {
    setOptionalBoolean(ENABLE_HTTP1_PROPERTY, enabled);
  }

  public Boolean getEnableHttp1() {
    return getOptionalBoolean(ENABLE_HTTP1_PROPERTY);
  }

  public void setAlpnEnabled(Boolean enabled) {
    setOptionalBoolean(ALPN_ENABLED_PROPERTY, enabled);
  }

  public Boolean getAlpnEnabled() {
    return getOptionalBoolean(ALPN_ENABLED_PROPERTY);
  }

  public void setFallbackEnabled(Boolean enabled) {
    setOptionalBoolean(FALLBACK_ENABLED_PROPERTY, enabled);
  }

  public Boolean getFallbackEnabled() {
    return getOptionalBoolean(FALLBACK_ENABLED_PROPERTY);
  }

  public void setProtocolErrorFallbackEnabled(Boolean enabled) {
    setOptionalBoolean(PROTOCOL_ERROR_FALLBACK_PROPERTY, enabled);
  }

  public Boolean getProtocolErrorFallbackEnabled() {
    return getOptionalBoolean(PROTOCOL_ERROR_FALLBACK_PROPERTY);
  }

  public void setAltSvcCacheEnabled(Boolean enabled) {
    setOptionalBoolean(ALT_SVC_CACHE_PROPERTY, enabled);
  }

  public Boolean getAltSvcCacheEnabled() {
    return getOptionalBoolean(ALT_SVC_CACHE_PROPERTY);
  }

  public void setHttp1OnlyCacheEnabled(Boolean enabled) {
    setOptionalBoolean(HTTP1_ONLY_CACHE_PROPERTY, enabled);
  }

  public Boolean getHttp1OnlyCacheEnabled() {
    return getOptionalBoolean(HTTP1_ONLY_CACHE_PROPERTY);
  }

  public void setH2cCacheEnabled(Boolean enabled) {
    setOptionalBoolean(H2C_CACHE_PROPERTY, enabled);
  }

  public Boolean getH2cCacheEnabled() {
    return getOptionalBoolean(H2C_CACHE_PROPERTY);
  }

  public void setHttp2PriorKnowledgeEnabled(Boolean enabled) {
    setOptionalBoolean(HTTP2_PRIOR_KNOWLEDGE_PROPERTY, enabled);
  }

  public Boolean getHttp2PriorKnowledgeEnabled() {
    return getOptionalBoolean(HTTP2_PRIOR_KNOWLEDGE_PROPERTY);
  }

  public void setHappyEyeballsDelayMs(Long value) {
    setOptionalLong(HAPPY_EYEBALLS_DELAY_PROPERTY, value);
  }

  public Long getHappyEyeballsDelayMs() {
    return getOptionalLong(HAPPY_EYEBALLS_DELAY_PROPERTY);
  }

  public void setHttp3BrokenCooldownMs(Long value) {
    setOptionalLong(HTTP3_BROKEN_COOLDOWN_PROPERTY, value);
  }

  public Long getHttp3BrokenCooldownMs() {
    return getOptionalLong(HTTP3_BROKEN_COOLDOWN_PROPERTY);
  }

  public void setHttp1OnlyCooldownMs(Long value) {
    setOptionalLong(HTTP1_ONLY_COOLDOWN_PROPERTY, value);
  }

  public Long getHttp1OnlyCooldownMs() {
    return getOptionalLong(HTTP1_ONLY_COOLDOWN_PROPERTY);
  }

  public void setH2cCacheTtlMs(Long value) {
    setOptionalLong(H2C_CACHE_TTL_PROPERTY, value);
  }

  public Long getH2cCacheTtlMs() {
    return getOptionalLong(H2C_CACHE_TTL_PROPERTY);
  }

  public void clearProfileOverrides() {
    removeProperty(ENABLE_HTTP3_PROPERTY);
    removeProperty(ENABLE_HTTP2_PROPERTY);
    removeProperty(ENABLE_HTTP1_PROPERTY);
    removeProperty(ALPN_ENABLED_PROPERTY);
    removeProperty(FALLBACK_ENABLED_PROPERTY);
    removeProperty(PROTOCOL_ERROR_FALLBACK_PROPERTY);
    removeProperty(ALT_SVC_CACHE_PROPERTY);
    removeProperty(HTTP1_ONLY_CACHE_PROPERTY);
    removeProperty(H2C_CACHE_PROPERTY);
    removeProperty(HTTP2_PRIOR_KNOWLEDGE_PROPERTY);
    removeProperty(HAPPY_EYEBALLS_DELAY_PROPERTY);
    removeProperty(HTTP3_BROKEN_COOLDOWN_PROPERTY);
    removeProperty(HTTP1_ONLY_COOLDOWN_PROPERTY);
    removeProperty(H2C_CACHE_TTL_PROPERTY);
  }

  private Boolean getOptionalBoolean(String key) {
    JMeterProperty property = getProperty(key);
    if (property == null || property instanceof NullProperty) {
      return null;
    }
    return property.getBooleanValue();
  }

  private void setOptionalBoolean(String key, Boolean value) {
    if (value == null) {
      removeProperty(key);
    } else {
      setProperty(key, value);
    }
  }

  private Long getOptionalLong(String key) {
    JMeterProperty property = getProperty(key);
    if (property == null || property instanceof NullProperty) {
      return null;
    }
    String text = property.getStringValue();
    if (text == null || text.trim().isEmpty()) {
      return null;
    }
    return Long.parseLong(text.trim());
  }

  private void setOptionalLong(String key, Long value) {
    if (value == null) {
      removeProperty(key);
    } else {
      setProperty(key, String.valueOf(value));
    }
  }

  @Override
  protected HTTPSampleResult sample(URL url, String method, boolean areFollowingRedirect,
                                    int depth) {
    LOG.trace("=== sample() ENTRY ===");
    LOG.trace("URL: {}, method: {}, depth: {}", url, method, depth);
    // Keep a local handle to the prepared result across path-local finally blocks that clear
    // {@code this.result}. Those finallys must drop the field pin for GC, but the outer catch
    // still needs the same object (cookies / request headers already applied) for errorResult —
    // otherwise connect failures rebuild a blank result and assertions on "Cookie Data:" fail.
    HTTPSampleResult preparedResult = null;
    // The listener of the exchange this turn collects, and when the collection began. The finally
    // below drops the field before the catch runs, and the catch still needs both to end an error
    // result when the request failed.
    HTTP2FutureResponseListener collectedListener = null;
    OptionalLong collectionStartNanos = OptionalLong.empty();
    long sentBeforeCollection = 0;
    // The client this turn sends or collects with, kept for the fallback in the catch below.
    HTTP2JettyClient sampleClient = null;
    try {
      HTTP2JettyClient client = clientForThisTurn();
      sampleClient = client;
      LOG.trace("=== Client obtained, proceeding with request ===");
      this.maxBufferSize = client.getMaxBufferSize();
      this.requestTimeout = client.getRequestTimeout();
      if (!isSyncRequest()) {
        if (Objects.isNull(this.asyncListener)) {
          this.result = buildResult(url, method); // Save the main result for next step
          preparedResult = this.result;
          this.pendingCompletionDepth = depth;
          HTTP2FutureResponseListener listener =
              new HTTP2FutureResponseListener(HTTP2JettyClient.getJettyBufferingMaxLength());
          // The client fires it: dispatching there is what lets an async request take part in the
          // HTTP/3 vs HTTP/2 race. Sending it from here reached the fallbacks all the same, through
          // the second stage, but went out as a lone HTTP/3 attempt with nothing racing it.
          client.dispatchAsync(this, this.result, listener);
          // Published only once the request is really on the wire. If the dispatch throws, the
          // controller must not be left waiting on a listener that nobody will ever complete.
          this.asyncListener = listener;
          holdAsyncClient(client);
          // Nothing to report yet: the async controller will hand this sampler back once the
          // response has arrived, and JMeterThread applies post-processors, assertions, listeners
          // and the transaction nesting to the result returned on that turn.
          return null;
        } else {
          // If there is a listener, it is processed using the result it had
          preparedResult = this.result;
          collectedListener = this.asyncListener;
          collectionStartNanos = OptionalLong.of(System.nanoTime());
          sentBeforeCollection = RequestsSentByThread.current();
          try {
            int completionDepth = depth > 0 ? depth : pendingCompletionDepth;
            this.result = sampleFromListener(
                this.result, areFollowingRedirect, completionDepth, this.asyncListener);
            preparedResult = this.result;
            return this.result;
          } finally {
            // Drop the buffering listener (unlimited body accumulator) as soon as the sample is
            // materialised — waiting until the next iterationStart pinned large responses across
            // the whole loop for every async sampler. Clear the field too: the returned reference
            // is enough for JMeterThread; keeping this.result until iterationStart pinned every
            // completed async body for the rest of the controller iteration.
            if (this.asyncListener != null) {
              this.asyncListener.releaseAfterSampleMaterialised();
            }
            this.asyncListener = null;
            releaseAsyncClient();
            this.result = null;
            this.pendingCompletionDepth = 0;
            restoreSuppressedPreProcessors();
          }
        }
      } else {
        HTTPSampleResult sampleResult = buildResult(url, method);
        preparedResult = sampleResult;
        this.result = sampleResult;
        try {
          return client.sample(this, sampleResult, areFollowingRedirect, depth);
        } finally {
          // Sync path: JMeterThread keeps the returned SampleResult; holding this.result until
          // iterationStart only duplicates that pin across the rest of the iteration.
          this.result = null;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return buildErrorResult(e, resolveErrorResult(preparedResult, url, method),
          collectedListener, collectionStartNanos,
          sentAgainSince(collectionStartNanos, sentBeforeCollection));
    } catch (Exception e) {
      logSampleFailure(e);

      Throwable cause = e.getCause();
      String causeInfo = cause != null
          ? cause.getClass().getName() + ": " + cause.getMessage()
          : "null";
      LOG.debug("Cause: {}", causeInfo);

      // Check if this is a protocol_error and attempt HTTP/1.1 fallback
      boolean isProtocolErrorCause = cause != null && ProtocolErrorException.isProtocolError(cause);
      boolean isProtocolErrorException = ProtocolErrorException.isProtocolError(e);
      LOG.debug("isProtocolError(cause): {}", isProtocolErrorCause);
      LOG.debug("isProtocolError(exception): {}", isProtocolErrorException);

      if ((isProtocolErrorCause || isProtocolErrorException)
          && !HpackFailureDetector.indicatesHpackFailure(e)
          && !HpackFailureDetector.indicatesHpackFailure(cause)) {
        HTTP2JettyClient fallbackClient = resolveClientForFallback(sampleClient);
        // The client owns the resolved answer: it already merges this sampler's own flags with
        // the JMeter properties, and it already turns the fallback off when HTTP/1.1 is disabled.
        // Re-deriving it from properties alone here ignored both, and retried over HTTP/1.1 even
        // against h2c-only endpoints where no request may go out as HTTP/1.1.
        boolean fallbackEnabled =
            fallbackClient != null && fallbackClient.isProtocolErrorFallbackEnabled();
        if (!fallbackEnabled) {
          LOG.warn("HTTP/2 protocol_error detected and fallback is DISABLED. "
              + "Request will fail.");
          LOG.warn("Error: {}", cause != null ? cause.getMessage() : e.getMessage());
          LOG.warn("To enable fallback, set blazemeter.http.protocolErrorFallbackEnabled=true "
              + "or blazemeter.http.disableFallback=false in user.properties or jmeter.properties, "
              + "and keep HTTP/1.1 enabled on the sampler");
        } else {
          LOG.warn("HTTP/2 protocol_error detected. Attempting fallback to HTTP/1.1");
          LOG.warn("Error: {}", cause != null ? cause.getMessage() : e.getMessage());

          try {
            HTTPSampleResult fallbackBase = resolveErrorResult(preparedResult, url, method);

            // Retry with HTTP/1.1 only
            LOG.info("Retrying request with HTTP/1.1 only: {}", url);
            HTTPSampleResult fallbackResult =
                fallbackClient.retryWithHTTP11Only(this, fallbackBase);

            if (fallbackResult != null && fallbackResult.isSuccessful()) {
              LOG.info("HTTP/1.1 fallback succeeded: status={}", fallbackResult.getResponseCode());
              if (collectionStartNanos.isPresent()) {
                // Sent again while collecting: the response ended the result when the fallback
                // got it, and the wait to be collected before it is still not the request's time.
                holdQueueWaitAsIdle(fallbackResult, collectedListener, collectionStartNanos,
                    fallbackResult.getEndTime());
              }
              return fallbackResult;
            } else {
              LOG.warn("HTTP/1.1 fallback returned unsuccessful result");
            }
          } catch (Exception fallbackException) {
            LOG.error("Failed to attempt HTTP/1.1 fallback", fallbackException);
          }
        }
      }

      return buildErrorResult(e, resolveErrorResult(preparedResult, url, method),
          collectedListener, collectionStartNanos,
          sentAgainSince(collectionStartNanos, sentBeforeCollection));
    } finally {
      // The use counts until the turn ends, not only from when it began: a sample longer than the
      // eviction period would otherwise leave a client it just used looking idle since the start,
      // and the next sweep would evict it with its connections still warm.
      if (sampleClient != null) {
        sampleClient.markUsed();
      }
    }
  }

  private HTTPSampleResult resolveErrorResult(HTTPSampleResult preparedResult, URL url,
                                              String method) {
    if (preparedResult != null) {
      return preparedResult;
    }
    if (this.result != null) {
      return this.result;
    }
    return buildResult(url, method);
  }

  /**
   * The client to retry this sample on, or {@code null} when it cannot be obtained. Used from the
   * failure path, where losing the client means there is nothing left to retry on. The client the
   * sample already used is preferred: asking the factory again re-reads the URL, which with a
   * function in it can name another origin and build another client.
   */
  private HTTP2JettyClient resolveClientForFallback(HTTP2JettyClient sampleClient) {
    if (sampleClient != null && !sampleClient.isStopped()) {
      return sampleClient;
    }
    try {
      return clientFactory.call();
    } catch (Exception e) {
      LOG.error("Could not obtain the client to evaluate the HTTP/1.1 fallback", e);
      return null;
    }
  }

  /**
   * Whether this turn collects an async exchange this sampler sent, with the client that sent it
   * still running. The client is held until then, so eviction leaves it alone; one stopped some
   * other way (the thread finishing) is not used, and the factory gives a running one instead.
   */
  private boolean collectingAsync() {
    return !isSyncRequest() && this.asyncListener != null && this.asyncClient != null
        && !this.asyncClient.isStopped();
  }

  /**
   * Keeps {@code client} as the one that sent the pending async exchange, and holds it against
   * idle eviction until the exchange is collected or dropped: the exchange can leave the wire long
   * before its completion turn, and collecting it may still need the client for a retry.
   */
  private void holdAsyncClient(HTTP2JettyClient client) {
    releaseAsyncClient();
    client.holdForCollection();
    this.asyncClient = client;
  }

  /** Forgets the client of the pending async exchange and gives back its eviction hold. */
  private void releaseAsyncClient() {
    HTTP2JettyClient held = this.asyncClient;
    this.asyncClient = null;
    if (held != null) {
      held.releaseFromCollection();
    }
  }

  /**
   * The client this turn sends or collects with. A collecting turn uses the client that sent the
   * exchange and, since that skips {@link #getClient()}, records the use itself: otherwise the
   * client's last use would still be the dispatch, and a request plus its wait for collection that
   * outlast the eviction period would get a client that was just used evicted on the next sweep.
   */
  private HTTP2JettyClient clientForThisTurn() throws Exception {
    if (collectingAsync()) {
      this.asyncClient.markUsed();
      return this.asyncClient;
    }
    return clientFactory.call();
  }

  protected Request sampleAsync(HTTPSampleResult result, HTTP2FutureResponseListener listener)
      throws Exception {

    HTTP2JettyClient client = clientFactory.call();
    return client.sampleAsync(this, result, listener);

  }

  protected HTTPSampleResult sampleFromListener(HTTPSampleResult result,
                                                boolean areFollowingRedirect,
                                                int depth, HTTP2FutureResponseListener listener)
      throws Exception {
    HTTP2JettyClient client = clientForThisTurn();
    return client.sampleFromListener(this, result, areFollowingRedirect,
        depth, listener);
  }

  private HTTPSampleResult buildResult(URL url, String method) {
    HTTPSampleResult result = new HTTPSampleResult();
    result.setSampleLabel(SampleResult.isRenameSampleLabel() ? getName() : url.toString());
    result.setHTTPMethod(method);
    result.setURL(url);
    return result;
  }

  /**
   * @param collectedListener   the listener of the async exchange this turn collected, or
   *                            {@code null}
   * @param collectionStartNanos when this turn began collecting it, or empty when the failure came
   *                            before any collection began
   * @param sentAgain           whether collecting it sent the request again
   * @see #endFailedResult
   */
  private HTTPSampleResult buildErrorResult(Exception e, HTTPSampleResult result,
                                            HTTP2FutureResponseListener collectedListener,
                                            OptionalLong collectionStartNanos,
                                            boolean sentAgain) {
    if (result.getStartTime() == 0) {
      result.sampleStart();
    }
    HTTP2FutureResponseListener listener =
        collectedListener != null ? collectedListener : this.asyncListener;
    if (result.getEndTime() == 0) {
      endFailedResult(result, listener, collectionStartNanos, sentAgain);
    } else if (sentAgain) {
      // A fallback sent while collecting got a response and ended the result with it, but it was
      // not a successful one, so the failure is still reported. That end is when the last attempt
      // really finished; the wait to be collected before it is still not the request's time.
      holdQueueWaitAsIdle(result, listener, collectionStartNanos, result.getEndTime());
    }
    Throwable failure =
        JmeterHttpClientExceptionMapper.forSampleResult(e, getAutoRedirects(), result.getURL());
    attachConnectAttempts(failure, result);
    return errorResult(failure, result);
  }

  /** Whether the current thread sent any request since a collection that began, if one did. */
  private static boolean sentAgainSince(OptionalLong collectionStartNanos, long sentBefore) {
    return collectionStartNanos.isPresent() && RequestsSentByThread.current() != sentBefore;
  }

  /**
   * Ends a failed result when the request really failed, and keeps the time it waited to be
   * collected out of its elapsed time.
   *
   * <p>A failed async request is collected on a later turn, behind the slower requests queued ahead
   * of it in the async controller, possibly long after it failed - and that wait is not the
   * request's time. What the collection does after it may be: the client can send the request
   * again (a GOAWAY retry, the HTTP/1.1 fallbacks, ...) and only give up once those attempts fail
   * too. So:
   * <ul>
   *   <li>When nothing was sent again, the result ends when the exchange did.</li>
   *   <li>Otherwise it ends now, when the last attempt failed, and the wait goes into
   *   {@code idleTime} - the field JMeter subtracts from {@code end - start}, and the one
   *   {@code HTTP2Controller} keeps a parent's pauses in. Moving the end back by the wait instead
   *   gave the same elapsed time but an end that never happened, and the controller, which spans
   *   its parent sample up to the latest child end, reported the parent short by it.</li>
   * </ul>
   * Whether anything was sent again comes from {@link RequestsSentByThread}, which counts every
   * request the collecting thread sends, rather than from each path that sends one having to
   * report it. How long the collection took cannot tell: the failure path's own logging alone can
   * take longer than a retry to a refused port.
   */
  private static void endFailedResult(HTTPSampleResult result,
                                      HTTP2FutureResponseListener listener,
                                      OptionalLong collectionStartNanos, boolean sentAgain) {
    OptionalLong exchangeEndNanos =
        listener == null ? OptionalLong.empty() : listener.getResponseEndNanos();
    if (!exchangeEndNanos.isPresent()) {
      result.sampleEnd();
      return;
    }
    long start = result.getStartTime();
    if (!sentAgain) {
      // On this result's own clock: its start came from sampleStart(), and the listener records
      // the exchange on the wall clock. See SampleClock.
      long exchangeEnd = listener.getResponseEndOn(result);
      if (exchangeEnd >= start - CLOCK_TRANSLATION_TOLERANCE_MILLIS) {
        // A failure within a millisecond of the start can translate to just before it; that is
        // the translation, not the request.
        result.setEndTime(Math.max(exchangeEnd, start));
      } else {
        result.sampleEnd();
      }
      return;
    }
    holdQueueWaitAsIdle(result, listener, collectionStartNanos, result.currentTimeInMillis());
  }

  /**
   * Ends a result that was sent again while being collected at {@code end}, holding the time it
   * waited to be collected as idle time. See
   * {@link HTTP2FutureResponseListener#endHoldingQueueWaitAsIdle}.
   *
   * <p>Also for a result a fallback already ended with the response it got: that end stays, since
   * it is when the last attempt finished, but the wait before the collection is no more the
   * request's time than when the fallback threw.
   */
  private static void holdQueueWaitAsIdle(HTTPSampleResult result,
                                          HTTP2FutureResponseListener listener,
                                          OptionalLong collectionStartNanos, long end) {
    if (listener == null) {
      result.setEndTime(end);
      return;
    }
    // Something was sent again, so a collection began: the turn that collects is the one that
    // sends again.
    listener.endHoldingQueueWaitAsIdle(result, collectionStartNanos.orElseGet(System::nanoTime),
        end);
  }

  /**
   * Recovers the per-address connection failures Jetty discarded while walking the resolved
   * addresses, so the response data shows every address tried and why, not only the last one.
   *
   * <p>Reads the client already cached for this thread instead of asking the factory: building one
   * here would be a side effect on the error path, and a sample that never got that far has
   * nothing recorded anyway.
   *
   * <p>The recorder keeps its attempts on the wall clock, so the sample's own start is converted
   * before being used to select them: comparing the two clocks directly dropped attempts of this
   * very sample, or picked up attempts of the previous one, by however far apart the clocks were.
   * The converted start is still only exact to the truncation of each reading, and can land a
   * millisecond after it really was: a refused connection to a loopback address fails within that
   * millisecond, so the start is moved back by the translation tolerance rather than drop it.
   * See {@link SampleClock}.
   */
  private void attachConnectAttempts(Throwable failure, HTTPSampleResult result) {
    if (failure == null || result.getURL() == null) {
      return;
    }
    try {
      HTTP2JettyClient client = CONNECTIONS.get().get(buildConnectionKey());
      if (client != null) {
        client.attachConnectAttempts(failure, result.getURL(), connectAttemptsSince(result));
      }
    } catch (Exception ignored) {
      // Diagnostics must never replace the failure the sample is actually reporting.
    }
  }

  /** The wall-clock time from which connection attempts belong to {@code result}'s sample. */
  @VisibleForTesting
  static long connectAttemptsSince(SampleResult result) {
    long sampleStart = result.getStartTime();
    // 0 is the recorder's "everything held", and must stay a 0 rather than become the distance
    // between the clocks.
    return sampleStart == 0
        ? 0
        : SampleClock.toWallClock(result, sampleStart) - CLOCK_TRANSLATION_TOLERANCE_MILLIS;
  }

  /**
   * Timeouts are expected sample outcomes under load (configured response timeout, stalled peer).
   * They must fail the {@link SampleResult}, but must not flood {@code jmeter.log} at ERROR with a
   * stack trace the way an unexpected plugin bug would.
   */
  private void logSampleFailure(Exception e) {
    if (isExpectedSampleFailure(e)) {
      LOG.debug("BlazeMeter HTTP sample failed", e);
    } else {
      LOG.error("BlazeMeter HTTP sample failed", e);
    }
  }

  @VisibleForTesting
  static boolean isExpectedSampleFailure(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof TimeoutException || current instanceof SocketTimeoutException
          || current instanceof ConnectException) {
        return true;
      }
    }
    return false;
  }

  /**
   * Builds an error sub-result from {@code parent} without inheriting its sub-result list.
   * {@link HTTPSampleResult#HTTPSampleResult(HTTPSampleResult)} copies {@code subResults} by
   * reference; adding that copy back onto the parent would make the error result a child of itself
   * and crash View Results Tree with {@link StackOverflowError} when it walks the tree.
   */
  HTTPSampleResult detachedErrorResult(Throwable cause, HTTPSampleResult parent) {
    HTTPSampleResult err = new HTTPSampleResult(parent);
    err.removeSubResults();
    return errorResult(cause, err);
  }

  /**
   * Error sample for an embedded resource that did not finish in time, shaped like JMeter HC4's
   * per-request socket timeout: the child's URL/label identify the resource, not the page
   * container, and its elapsed time covers the wait until we gave up. That elapsed end time is what
   * {@link SampleResult#addSubResult} uses to push the container's clock forward; stamping
   * {@code sampleStart}/{@code sampleEnd} back-to-back left elapsed at ~0 and made the page look
   * like it finished when the last fast image landed.
   *
   * @param startedAtNanos {@link System#nanoTime()} when this resource's attempt began (dispatch /
   *                       listener start). Monotonic, so the reported duration is the wait itself
   *                       and not the wait plus whatever the machine clock did meanwhile
   */
  private HTTPSampleResult embeddedTimeoutErrorResult(HTTP2Sampler embeddedSampler,
                                                      long startedAtNanos) {
    HTTPSampleResult err = new HTTPSampleResult();
    URL url = resolveEmbeddedResourceUrl(embeddedSampler);
    if (url != null) {
      err.setURL(url);
      err.setSampleLabel(SampleResult.isRenameSampleLabel()
          ? embeddedSampler.getName()
          : url.toString());
    } else if (embeddedSampler.getName() != null) {
      err.setSampleLabel(embeddedSampler.getName());
    }
    err.setHTTPMethod(HTTPConstants.GET);
    long elapsedMs =
        Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos));
    // Start on this result's own clock and the wait measured monotonically, so both the timestamps
    // and the duration hold whichever end of the interval setStampAndTime takes as its stamp.
    SampleClock.stampInterval(err, SampleClock.fromNanoTime(err, startedAtNanos), elapsedMs);
    err.setConnectTime(0L);
    err.setLatency(0L);
    return errorResult(new SocketTimeoutException("Read timed out"), err);
  }

  /**
   * When this resource's attempt went out, as a {@link System#nanoTime()} reading, falling back to
   * now for a sampler whose request never reached the transport.
   */
  private long embeddedAttemptStartNanos(HTTP2Sampler embeddedSampler) {
    HTTP2FutureResponseListener listener = embeddedSampler.getFutureResponseListener();
    return listener == null
        ? System.nanoTime()
        : listener.getResponseStartNanos().orElseGet(System::nanoTime);
  }

  private URL resolveEmbeddedResourceUrl(HTTP2Sampler embeddedSampler) {
    HTTP2FutureResponseListener listener = embeddedSampler.getFutureResponseListener();
    if (listener != null && listener.getRequest() != null
        && listener.getRequest().getURI() != null) {
      try {
        return listener.getRequest().getURI().toURL();
      } catch (IllegalArgumentException | MalformedURLException e) {
        // Fall through to the sampler URL.
      }
    }
    try {
      return embeddedSampler.getUrl();
    } catch (MalformedURLException e) {
      return null;
    }
  }

  /**
   * Cancels every still-pending embedded request and reports each as a failed child with that
   * resource's URL (JMeter-style), instead of a single container-cloned timeout stub.
   */
  private void failPendingEmbeddedRequestsWithTimeout(List<TestElement> samplers,
                                                      HTTPSampleResult subres) {
    List<TestElement> pending = new ArrayList<>(samplers);
    samplers.clear();
    for (TestElement element : pending) {
      HTTP2Sampler embedded = (HTTP2Sampler) element;
      long startedAtNanos = embeddedAttemptStartNanos(embedded);
      HTTP2FutureResponseListener listener = embedded.getFutureResponseListener();
      if (listener != null && !listener.isDone() && !listener.isCancelled()) {
        listener.cancel(true);
      }
      subres.addSubResult(embeddedTimeoutErrorResult(embedded, startedAtNanos));
      // After the result, which reads the listener: the child is discarded here, and it still
      // holds its client against eviction until its pending state is cleared.
      embedded.clearPendingSampleState();
    }
    setParentSampleSuccess(subres, false);
  }

  /**
   * Copies Jetty/ALPN/protocol flags from this sampler onto an embedded-resource child sampler so
   * child requests obey the same profile as the parent. Without this, a fresh {@link HTTP2Sampler}
   * falls back to default profile semantics (typically HTTP/1.1 enabled), which incorrectly applies
   * the global HTTP/1.1-only origin cache ({@link HTTP2JettyClient}) even when the parent has
   * HTTP/1.1 explicitly disabled (e.g. HTTP/2-only mode).
   */
  private void copyJettyProtocolSettingsToEmbeddedSampler(HTTP2Sampler embedded) {
    embedded.setProfile(getProfile());
    embedded.setEnableHttp3(getEnableHttp3());
    embedded.setEnableHttp2(getEnableHttp2());
    embedded.setEnableHttp1(getEnableHttp1());
    embedded.setAlpnEnabled(getAlpnEnabled());
    embedded.setFallbackEnabled(getFallbackEnabled());
    embedded.setProtocolErrorFallbackEnabled(getProtocolErrorFallbackEnabled());
    embedded.setAltSvcCacheEnabled(getAltSvcCacheEnabled());
    embedded.setHttp1OnlyCacheEnabled(getHttp1OnlyCacheEnabled());
    embedded.setH2cCacheEnabled(getH2cCacheEnabled());
    embedded.setHttp2PriorKnowledgeEnabled(getHttp2PriorKnowledgeEnabled());
    embedded.setHappyEyeballsDelayMs(getHappyEyeballsDelayMs());
    embedded.setHttp3BrokenCooldownMs(getHttp3BrokenCooldownMs());
    embedded.setHttp1OnlyCooldownMs(getHttp1OnlyCooldownMs());
    embedded.setH2cCacheTtlMs(getH2cCacheTtlMs());
    embedded.setHttp1UpgradeEnabled(isHttp1UpgradeEnabled());
    copyTimeoutsToEmbeddedSampler(embedded);
  }

  /**
   * Propagates Connect Timeout and Response Timeout to an embedded-resource child sampler.
   *
   * <p>JMeter builds its embedded-resource samplers with {@code base.clone()}
   * ({@code HTTPSamplerBase.ASyncSample}), so they inherit every configured property, timeouts
   * included. This plugin builds them from a fresh {@link HTTP2Sampler} instead, which reports 0
   * for both - and 0 means "no timeout" in JMeter, exactly as it does here. The result was that an
   * embedded request never received a deadline even when the user had configured one on the parent:
   * {@code HTTP2JettyClient} only calls {@code Request.timeout(..)} for a value above 0, so a
   * stalled resource left the polling loop in {@link #downloadPageResources} waiting forever.
   *
   * <p>The raw property strings are copied rather than the {@code int} values so that "unset" stays
   * unset instead of becoming a literal "0".
   */
  private void copyTimeoutsToEmbeddedSampler(HTTP2Sampler embedded) {
    embedded.setConnectTimeout(getPropertyAsString(CONNECT_TIMEOUT));
    embedded.setResponseTimeout(getPropertyAsString(RESPONSE_TIMEOUT));
  }

  /**
   * Factory for HTTP(S) embedded-resource children. Tests can override to inject a failing
   * client without changing the download loop.
   */
  protected HTTP2Sampler newHttpEmbeddedSampler() {
    return new HTTP2Sampler();
  }

  /**
   * Configures an HTTP(S) embedded-resource child the way JMeter's {@code ASyncSample} does via
   * {@code base.clone()}: same timeouts, managers, redirects, image-parser and MD5 flags as the
   * parent. Concurrent children get a CacheManager proxy and a cloned CookieManager so siblings do
   * not share mutable cookie state mid-page.
   *
   * <p>Also copies keep-alive, content encoding, concurrent-download flags and embedded URL
   * allow/exclude regexes so a nested HTML resource (iframe) that itself runs
   * {@link #downloadPageResources} behaves like a JMeter clone of the parent, not a fresh sampler
   * with defaults.
   */
  private void configureHttpEmbeddedSampler(HTTP2Sampler embedded, URL url,
                                            boolean concurrent) {
    copyJettyProtocolSettingsToEmbeddedSampler(embedded);
    embedded.setMethod(HTTPConstants.GET);
    embedded.setSyncRequest(!concurrent);
    embedded.setProtocol(url.getProtocol());
    embedded.setDomain(url.getHost() != null ? url.getHost() : "");
    embedded.setPort(url.getPort());
    embedded.setFollowRedirects(getFollowRedirects());
    embedded.setAutoRedirects(getAutoRedirects());
    embedded.setPath(pathWithQuery(url));
    embedded.setImageParser(isImageParser());
    embedded.setMD5(useMD5() || JMeterUtils.getPropDefault(
        "httpsampler.embedded_resources_use_md5", false));
    embedded.setUseKeepAlive(getUseKeepAlive());
    embedded.setContentEncoding(getContentEncoding());
    // Nested embeds (child parses HTML) must keep the parent's parallel-download and URL filter
    // settings; the {@code concurrent} parameter only controls this child's sync vs async send.
    embedded.setConcurrentDwn(isConcurrentDwn());
    embedded.setConcurrentPool(getConcurrentPool());
    embedded.setEmbeddedUrlRE(getEmbeddedUrlRE());
    embedded.setEmbeddedUrlExcludeRE(getEmbededUrlExcludeRE());

    embedded.setProxyHost(getProxyHost());
    embedded.setProxyPortInt(String.valueOf(getProxyPortInt()));
    embedded.setProxyScheme(getProxyScheme());
    embedded.setProxyUser(getProxyUser());
    embedded.setProxyPass(getProxyPass());

    embedded.setHeaderManager(getHeaderManager());
    embedded.setAuthManager(getAuthManager());
    if (getCacheManager() != null) {
      embedded.setCacheManager(getCacheManager().createCacheManagerProxy());
    }
    if (getCookieManager() != null) {
      if (concurrent) {
        embedded.setCookieManager((org.apache.jmeter.protocol.http.control.CookieManager)
            getCookieManager().clone());
      } else {
        embedded.setCookieManager(getCookieManager());
      }
    }
  }

  private static String pathWithQuery(URL url) {
    if (url.getQuery() == null) {
      return url.getPath();
    }
    return url.getPath() + "?" + url.getQuery();
  }

  private void mergeEmbeddedCookiesIntoParent(HTTP2Sampler embedded) {
    org.apache.jmeter.protocol.http.control.CookieManager parent = getCookieManager();
    org.apache.jmeter.protocol.http.control.CookieManager child = embedded.getCookieManager();
    if (parent == null || child == null || parent == child) {
      return;
    }
    for (JMeterProperty property : child.getCookies()) {
      parent.add((org.apache.jmeter.protocol.http.control.Cookie) property.getObjectValue());
    }
  }

  /**
   * Builds an embedded-resource child sampler for a {@code file://} URL discovered by the HTML
   * parser (e.g. a relative {@code href}/{@code src} resolved against a {@code file://} parent).
   * {@code setImageParser} is enabled for {@code .html}/{@code .htm} targets so nested embedded
   * resources (e.g. an iframe pointing at another local HTML file) are themselves parsed and
   * downloaded, matching how a real HTTP-embedded HTML resource would recurse.
   *
   * <p>{@code file://} embeds are always completed inline (synchronously), even when concurrent
   * download is enabled: there is no HTTP transport to race, and Jetty async dispatch does not
   * apply. JMeter's {@code ASyncSample} still runs them on the pool thread via
   * {@code HTTPFileImpl}; content and nesting match, only the pool scheduling differs.
   */
  private HTTP2Sampler newFileEmbeddedSampler(URL url) {
    HTTP2Sampler fileSampler = new HTTP2Sampler();
    copyJettyProtocolSettingsToEmbeddedSampler(fileSampler);
    String path = url.getPath();
    boolean htmlResource = path != null
        && (path.endsWith(".html") || path.endsWith(".htm"));
    fileSampler.setImageParser(htmlResource);
    fileSampler.setMethod(HTTPConstants.GET);
    fileSampler.setProtocol(url.getProtocol());
    fileSampler.setDomain(url.getHost() != null ? url.getHost() : "");
    fileSampler.setPort(url.getPort());
    fileSampler.setPath(pathWithQuery(url));
    fileSampler.setHeaderManager(getHeaderManager());
    fileSampler.setCookieManager(getCookieManager());
    fileSampler.setMD5(useMD5() || JMeterUtils.getPropDefault(
        "httpsampler.embedded_resources_use_md5", false));
    return fileSampler;
  }

  /** {@code file://} URLs have no HTTP-style path to label sub-results with; build one instead. */
  private static String formatFileEmbeddedLabel(URL url, int index) {
    String path = url.getPath();
    if (path != null && path.startsWith("/")) {
      path = path.substring(1);
    }
    return url.getProtocol() + ":" + path + "-" + index;
  }

  private static void relabelFileEmbeddedChildren(HTTPSampleResult parent) {
    int childIndex = 0;
    for (SampleResult child : parent.getSubResults()) {
      if (child instanceof HTTPSampleResult) {
        HTTPSampleResult httpChild = (HTTPSampleResult) child;
        if (httpChild.getURL() != null
            && "file".equalsIgnoreCase(httpChild.getURL().getProtocol())) {
          httpChild.setSampleLabel(
              formatFileEmbeddedLabel(httpChild.getURL(), childIndex++));
          relabelFileEmbeddedChildren(httpChild);
        }
      }
    }
  }

  /**
   * Builds the client for {@code connectionKey} and caches it under that same key. The key is the
   * one the caller just failed to find: reading the URL again here re-ran any function in it
   * (JMeter 5.6 executes a function on every read unless {@code function.cache.per.iteration} is
   * set), so a {@code ${__Random(...)}} host or port gave a different key, and when that key
   * already had a client the {@code put} replaced it without stopping it - a client, and its
   * threads, nobody could reach or stop any more (issue #169).
   */
  private HTTP2JettyClient buildClient(HTTP2ClientKey connectionKey) throws Exception {
    // Resolved before the client exists: a bad source address must fail the sample without
    // leaving an orphaned client behind, and it is the cheapest thing here to get wrong.
    InetAddress sourceAddress = resolveSourceAddress();
    HTTP2JettyClient client = new HTTP2JettyClient(isHttp1UpgradeEnabled(),
        "http2[" + connectionKey.target + ":" + Thread.currentThread().getId() + "]",
        buildProfileConfig(), getDNSResolver());
    if (sourceAddress != null) {
      client.setSourceAddress(sourceAddress);
    }
    client.start();
    CONNECTIONS.get().put(connectionKey, client);
    return client;
  }

  private HTTP2ClientKey buildConnectionKey() throws MalformedURLException {
    return new HTTP2ClientKey(getUrl(), !getProxyHost().isEmpty(), getProxyScheme(), getProxyHost(),
        getProxyPortInt(), buildProfileKey());
  }

  private HTTP2ClientProfileConfig buildProfileConfig() {
    return HTTP2ClientProfileConfig.builder()
        .profile(getProfile())
        .enableHttp3(getEnableHttp3())
        .enableHttp2(getEnableHttp2())
        .enableHttp1(getEnableHttp1())
        .alpnEnabled(getAlpnEnabled())
        .fallbackEnabled(getFallbackEnabled())
        .protocolErrorFallbackEnabled(getProtocolErrorFallbackEnabled())
        .altSvcCacheEnabled(getAltSvcCacheEnabled())
        .http1OnlyCacheEnabled(getHttp1OnlyCacheEnabled())
        .h2cCacheEnabled(getH2cCacheEnabled())
        .http2PriorKnowledgeEnabled(getHttp2PriorKnowledgeEnabled())
        .happyEyeballsDelayMs(getHappyEyeballsDelayMs())
        .http3BrokenCooldownMs(getHttp3BrokenCooldownMs())
        .http1OnlyCooldownMs(getHttp1OnlyCooldownMs())
        .h2cCacheTtlMs(getH2cCacheTtlMs())
        .build();
  }

  private String buildProfileKey() {
    StringBuilder key = new StringBuilder();
    key.append(getProfile());
    appendBooleanKey(key, "h3", getEnableHttp3());
    appendBooleanKey(key, "h2", getEnableHttp2());
    appendBooleanKey(key, "h1", getEnableHttp1());
    appendBooleanKey(key, "alpn", getAlpnEnabled());
    appendBooleanKey(key, "fb", getFallbackEnabled());
    appendBooleanKey(key, "pef", getProtocolErrorFallbackEnabled());
    appendBooleanKey(key, "altsvc", getAltSvcCacheEnabled());
    appendBooleanKey(key, "h1c", getHttp1OnlyCacheEnabled());
    appendBooleanKey(key, "h2cc", getH2cCacheEnabled());
    appendBooleanKey(key, "h2pk", getHttp2PriorKnowledgeEnabled());
    appendLongKey(key, "he", getHappyEyeballsDelayMs());
    appendLongKey(key, "h3cd", getHttp3BrokenCooldownMs());
    appendLongKey(key, "h1cd", getHttp1OnlyCooldownMs());
    appendLongKey(key, "h2cttl", getH2cCacheTtlMs());
    appendBooleanKey(key, "h2cup", isHttp1UpgradeEnabled());
    appendSourceAddressKey(key);
    appendDnsResolverKey(key);
    return key.toString();
  }

  /**
   * The local address outgoing connections must be bound to - the sampler's "Source address"
   * field (IP spoofing), or the {@code httpclient.localaddress} property.
   *
   * <p>A bad host name, IP or interface propagates out and fails the sample, which is what HC4
   * does by letting {@code getIpSourceAddress} throw out of {@code setupRequest}. Silently falling
   * back to the default interface would make a spoofing plan look like it works while every
   * request leaves from the wrong address.
   */
  private InetAddress resolveSourceAddress() throws Exception {
    if (!JMeterSourceAddressResolver.isConfigured(this)) {
      return null;
    }
    return JMeterSourceAddressResolver.resolve(this);
  }

  /**
   * Jetty binds the source address per client, not per request, so a cached client carries the one
   * it was built with. Keying on the raw configuration - not on the resolved address - keeps this
   * off the per-sample path: resolving a device name walks the interface list.
   */
  private void appendSourceAddressKey(StringBuilder key) {
    String sourceAddress = JMeterSourceAddressResolver.cacheKeyFor(this);
    if (!sourceAddress.isEmpty()) {
      key.append(";ipsrc=").append(sourceAddress);
    }
  }

  /**
   * A cached client carries the DNS Cache Manager it was built with, so two samplers under
   * different managers (or one with a manager and one without) must not share it. Identity is
   * enough: JMeter clones the manager once per thread and the client cache is per thread too, so
   * the instance is stable for as long as the entry can be reused.
   */
  private void appendDnsResolverKey(StringBuilder key) {
    DNSCacheManager dnsCacheManager = getDNSResolver();
    key.append(";dns=")
        .append(dnsCacheManager == null ? "-" : System.identityHashCode(dnsCacheManager));
  }

  private void appendBooleanKey(StringBuilder key, String name, Boolean value) {
    key.append(';').append(name).append('=').append(value == null ? "-" : value);
  }

  private void appendLongKey(StringBuilder key, String name, Long value) {
    key.append(';').append(name).append('=').append(value == null ? "-" : value);
  }

  private HTTP2JettyClient getClient() throws Exception {
    Map<HTTP2ClientKey, HTTP2JettyClient> clients = CONNECTIONS.get();
    HTTP2ClientKey key = buildConnectionKey();
    evictIdleClients(clients, key);
    HTTP2JettyClient client = clients.containsKey(key) ? clients.get(key)
        : buildClient(key);
    client.markUsed();
    return client;
  }

  /**
   * Releases this thread's clients that have not been used for the eviction period, the way a
   * garbage collector reclaims what is no longer reachable: a client that keeps being used stays
   * warm, one that is not is stopped and its threads and memory go back, and it is simply built
   * again if the thread comes back to that origin. Long runs that keep reaching new origins (a CSV
   * of tenants, rotating hosts) otherwise keep one client per origin per thread until the thread
   * ends.
   *
   * <p>Never evicts {@code inUse}, the client about to be returned, a client with a request still
   * queued or on the wire, nor one an async sampler holds for an exchange it has not collected yet,
   * even when the response already arrived. Sweeps at most
   * every few seconds per thread, so the check costs nothing on the sampling path.
   */
  private static void evictIdleClients(Map<HTTP2ClientKey, HTTP2JettyClient> clients,
                                       HTTP2ClientKey inUse) {
    if (clients.size() <= 1) {
      return;
    }
    long evictAfterMillis = clientIdleEvictionMillis();
    if (evictAfterMillis <= 0) {
      return;
    }
    long[] lastSweep = LAST_EVICTION_SWEEP.get();
    long now = System.nanoTime();
    long sweepIntervalNanos = TimeUnit.MILLISECONDS.toNanos(
        Math.min(MAX_EVICTION_SWEEP_INTERVAL_MS, Math.max(1, evictAfterMillis / 2)));
    if (lastSweep[0] != NEVER_SWEPT && now - lastSweep[0] < sweepIntervalNanos) {
      return;
    }
    lastSweep[0] = now;
    Iterator<Map.Entry<HTTP2ClientKey, HTTP2JettyClient>> entries = clients.entrySet().iterator();
    while (entries.hasNext()) {
      Map.Entry<HTTP2ClientKey, HTTP2JettyClient> entry = entries.next();
      HTTP2JettyClient candidate = entry.getValue();
      if (entry.getKey().equals(inUse)
          || candidate.getIdleMillis() < evictAfterMillis
          || candidate.isHeldForCollection()
          || candidate.hasExchangesInFlight()) {
        continue;
      }
      entries.remove();
      // Stopped from now on, though the reaper has not run stop() yet: nothing may start one of its
      // protocol variants in between, or that variant would outlive the stop.
      candidate.retire();
      LOG.debug("Evicting BlazeMeter HTTP client for {} after {} ms unused",
          entry.getKey().target, candidate.getIdleMillis());
      reapEvictedClient(candidate);
    }
  }

  /**
   * Hands an evicted client to the reaper, or stops it on this thread when the reaper already has
   * {@link #maxPendingEvictedClientStops} stops waiting. One reaper serves every JMeter thread:
   * when clients are evicted faster than it stops them, its queue would keep growing, each queued
   * client still running with its selectors and buffers. Past the limit, the thread that evicts
   * pays the stop itself, before its own request, so the clients waiting to be stopped never pass
   * the limit.
   */
  private static void reapEvictedClient(HTTP2JettyClient client) {
    if (PENDING_EVICTED_CLIENT_STOPS.incrementAndGet() > maxPendingEvictedClientStops) {
      PENDING_EVICTED_CLIENT_STOPS.decrementAndGet();
      stopEvictedClient(client);
      return;
    }
    try {
      CLIENT_REAPER.execute(() -> {
        try {
          stopEvictedClient(client);
        } finally {
          PENDING_EVICTED_CLIENT_STOPS.decrementAndGet();
        }
      });
    } catch (RuntimeException e) {
      PENDING_EVICTED_CLIENT_STOPS.decrementAndGet();
      stopEvictedClient(client);
    }
  }

  @VisibleForTesting
  static int getPendingEvictedClientStops() {
    return PENDING_EVICTED_CLIENT_STOPS.get();
  }

  private static void stopEvictedClient(HTTP2JettyClient client) {
    try {
      client.stop();
    } catch (Exception e) {
      if (HTTP2JettyClient.isExpectedShutdownException(e)) {
        LOG.debug("Evicted BlazeMeter HTTP client stopped with: {}", e.toString());
      } else {
        LOG.warn("Error while stopping an evicted BlazeMeter HTTP client", e);
      }
    }
  }

  @VisibleForTesting
  static long clientIdleEvictionMillis() {
    String configured = BzmHttpPluginProperties.getPropDefault(CLIENT_IDLE_EVICTION_PROPERTY, null);
    if (configured == null || configured.trim().isEmpty()) {
      configured = BzmHttpPluginProperties.getPropDefault(IDLE_TIMEOUT_PROPERTY,
          String.valueOf(DEFAULT_CONNECTION_IDLE_TIMEOUT_MS));
    }
    try {
      return Long.parseLong(configured.trim());
    } catch (NumberFormatException e) {
      return DEFAULT_CONNECTION_IDLE_TIMEOUT_MS;
    }
  }

  /**
   * Waits, up to {@code timeoutMillis}, for the reaper to stop every client evicted so far. Threads
   * stop their own clients when they finish, but an evicted client waits in the reaper's queue
   * with its selectors and buffers until its turn comes; without this, the end of a test could
   * leave some of them running, which in the GUI outlives the test until the reaper gets to them.
   *
   * <p>The reaper runs one task at a time in order, so a marker task completes only after every
   * stop queued before it. The marker is queued even when the reaper looks idle: an empty queue
   * and no active task is no barrier, since a worker that has just taken a stop from the queue
   * does not count as active until it starts running it.
   *
   * @return whether every stop queued before the call finished in time.
   */
  /** What is left of this test's wait for evicted clients, starting it on the first call. */
  private static long remainingTestEndWaitMillis() {
    synchronized (TEST_END_WAIT_LOCK) {
      long now = System.nanoTime();
      if (testEndWaitDeadlineNanos == NO_TEST_END_WAIT_DEADLINE) {
        testEndWaitDeadlineNanos =
            now + TimeUnit.MILLISECONDS.toNanos(EVICTED_CLIENTS_STOP_TIMEOUT_MS);
      }
      return TimeUnit.NANOSECONDS.toMillis(testEndWaitDeadlineNanos - now);
    }
  }

  @VisibleForTesting
  static boolean awaitEvictedClientsStopped(long timeoutMillis) {
    java.util.concurrent.Future<?> marker = CLIENT_REAPER.submit(() -> { });
    try {
      marker.get(timeoutMillis, TimeUnit.MILLISECONDS);
      return true;
    } catch (TimeoutException e) {
      LOG.warn("Evicted BlazeMeter HTTP clients still stopping after {} ms; {} left in the queue",
          timeoutMillis, CLIENT_REAPER.getQueue().size());
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (java.util.concurrent.ExecutionException e) {
      // The marker does nothing, so it cannot fail; the stops before it log their own failures.
      return true;
    }
  }

  private static ThreadPoolExecutor newClientReaper() {
    ThreadPoolExecutor reaper = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
        new LinkedBlockingQueue<>(), runnable -> {
          Thread thread = new Thread(runnable, "http2-client-reaper");
          thread.setDaemon(true);
          return thread;
        });
    reaper.allowCoreThreadTimeOut(true);
    return reaper;
  }

  /**
   * JMeter 5.6.3's {@code HTTPSampleResult.isRedirect()} only recognizes a {@code 307} as a
   * redirect for GET/HEAD, so a POST/PUT/PATCH/DELETE + 307 is returned as-is by the inherited
   * {@code resultProcessing()} - {@link #followRedirects} below is never even reached. See
   * {@link Rfc9110Redirects} for the fix this ports (apache/jmeter PR #6658) and why it's applied
   * this way instead of overriding {@code HTTPSampleResult.isRedirect()} directly. This drives
   * the follow-up itself only for that one gap, then hands off to the inherited
   * {@code resultProcessing()} (marking {@code areFollowingRedirect=true}) for everything else
   * (embedded resources, etc.) exactly as it would normally run. Falls back to the unfixed
   * inherited behavior when {@link Rfc9110Redirects#useLegacyMethodHandling()}.
   */
  @Override
  public HTTPSampleResult resultProcessing(final boolean pAreFollowingRedirect,
                                           final int frameDepth, final HTTPSampleResult pRes) {
    if (!Rfc9110Redirects.useLegacyMethodHandling()
        && !pAreFollowingRedirect
        && !pRes.isRedirect()
        && Rfc9110Redirects.isRedirect(pRes.getResponseCode())
        && getFollowRedirects()) {
      HTTPSampleResult followed = followRedirects(pRes, frameDepth);
      return super.resultProcessing(true, frameDepth, followed);
    }
    return super.resultProcessing(pAreFollowingRedirect, frameDepth, pRes);
  }

  /**
   * Ported from {@code HTTPSamplerBase.followRedirects} (JMeter 5.6.3) with the fix from
   * apache/jmeter PR #6658 (see {@link Rfc9110Redirects} and {@link #resultProcessing}):
   * {@code computeMethodForRedirect} now takes the response code into account so 307/308
   * preserve the original method (RFC 9110 sections 15.4.8/15.4.9), instead of always rewriting
   * to GET like 301/302/303 do. Uses {@link Rfc9110Redirects#isRedirect} instead of
   * {@code HTTPSampleResult.isRedirect()} to decide whether to keep following a redirect chain,
   * for the same reason {@link #resultProcessing} avoids relying on that method for 307. Falls
   * back to the inherited, unfixed JMeter behavior when
   * {@link Rfc9110Redirects#useLegacyMethodHandling()}.
   */
  @Override
  protected HTTPSampleResult followRedirects(HTTPSampleResult res, int frameDepth) {
    if (Rfc9110Redirects.useLegacyMethodHandling()) {
      return super.followRedirects(res, frameDepth);
    }
    HTTPSampleResult totalRes = new HTTPSampleResult(res);
    totalRes.addRawSubResult(res);
    HTTPSampleResult lastRes = res;

    int redirect;
    for (redirect = 0; redirect < MAX_REDIRECTS; redirect++) {
      boolean invalidRedirectUrl = false;
      String location = lastRes.getRedirectLocation();
      if (JMeterUtils.getPropDefault("httpsampler.redirect.removeslashdotdot", true)) {
        location = ConversionUtils.removeSlashDotDot(location);
      }
      location = encodeSpaces(location);
      String method = computeMethodForRedirect(lastRes.getHTTPMethod(), lastRes.getResponseCode());

      try {
        URL url = ConversionUtils.makeRelativeURL(lastRes.getURL(), location);
        url = ConversionUtils.sanitizeUrl(url).toURL();
        HTTPSampleResult tempRes = sample(url, method, true, frameDepth);
        if (tempRes != null) {
          lastRes = tempRes;
        } else {
          break;
        }
      } catch (MalformedURLException | URISyntaxException e) {
        errorResult(e, lastRes);
        invalidRedirectUrl = true;
      }
      if (lastRes.getSubResults() != null && lastRes.getSubResults().length > 0) {
        for (SampleResult sub : lastRes.getSubResults()) {
          totalRes.addSubResult(sub);
        }
      } else if (!invalidRedirectUrl) {
        totalRes.addSubResult(lastRes);
      }

      if (!Rfc9110Redirects.isRedirect(lastRes.getResponseCode())) {
        break;
      }
    }
    if (redirect >= MAX_REDIRECTS) {
      lastRes = errorResult(
          new IOException("Exceeded maximum number of redirects: " + MAX_REDIRECTS),
          new HTTPSampleResult(lastRes));
      totalRes.addSubResult(lastRes);
    }

    totalRes.setSampleLabel(totalRes.getSampleLabel() + "->" + lastRes.getSampleLabel());
    totalRes.setURL(lastRes.getURL());
    totalRes.setHTTPMethod(lastRes.getHTTPMethod());
    totalRes.setQueryString(lastRes.getQueryString());
    totalRes.setRequestHeaders(lastRes.getRequestHeaders());
    totalRes.setResponseData(lastRes.getResponseData());
    totalRes.setResponseCode(lastRes.getResponseCode());
    totalRes.setSuccessful(lastRes.isSuccessful());
    totalRes.setResponseMessage(lastRes.getResponseMessage());
    totalRes.setDataType(lastRes.getDataType());
    totalRes.setResponseHeaders(lastRes.getResponseHeaders());
    totalRes.setContentType(lastRes.getContentType());
    totalRes.setDataEncoding(lastRes.getDataEncodingNoDefault());
    return totalRes;
  }

  private String computeMethodForRedirect(String initialMethod, String responseCode) {
    if (HTTPConstants.SC_TEMPORARY_REDIRECT.equals(responseCode)
        || HTTPConstants.SC_PERMANENT_REDIRECT.equals(responseCode)) {
      return initialMethod;
    }
    if (!HTTPConstants.HEAD.equalsIgnoreCase(initialMethod)) {
      return HTTPConstants.GET;
    }
    return initialMethod;
  }

  static void registerParser(String contentType, String className) {
    LOG.info("Parser for {} is {}", contentType, className);
    PARSERS_FOR_CONTENT_TYPE.put(contentType, className);
  }

  /**
   * JMeter batch runs configure HTML parsers via {@code -q jmeter-batch.properties}, loaded after
   * this class may already have been initialized - so register parsers lazily on first use
   * instead of in a static block, to read whatever properties are actually in effect by then.
   */
  private static void ensureResponseParsersLoaded() {
    if (!PARSERS_FOR_CONTENT_TYPE.isEmpty()) {
      return;
    }
    synchronized (PARSERS_FOR_CONTENT_TYPE) {
      if (PARSERS_FOR_CONTENT_TYPE.isEmpty()) {
        loadResponseParsersFromProperties();
      }
    }
  }

  private static void loadResponseParsersFromProperties() {
    String responseParsers = JMeterUtils.getProperty("HTTPResponse.parsers"); //$NON-NLS-1$
    String[] parsers = JOrphanUtils.split(responseParsers, " ", true); // empty array for null
    for (final String parser : parsers) {
      String classname = JMeterUtils.getProperty(parser + ".className"); //$NON-NLS-1$
      if (classname == null) {
        LOG.error("Cannot find .className property for {}, ensure you set property: '{}.className'",
            parser, parser);
        continue;
      }
      String typeList = JMeterUtils.getProperty(parser + ".types"); //$NON-NLS-1$
      if (typeList != null) {
        String[] types = JOrphanUtils.split(typeList, " ", true);
        for (final String type : types) {
          registerParser(type, classname);
        }
      } else {
        LOG.warn(
            "Cannot find .types property for {}, as a consequence parser "
                + "will not be used, to make it usable, define property:'{}.types'",
            parser, parser);
      }
    }
  }

  private LinkExtractorParser getParser(HTTPSampleResult res)
      throws LinkExtractorParseException {
    ensureResponseParsersLoaded();
    String parserClassName =
        PARSERS_FOR_CONTENT_TYPE.get(res.getMediaType());
    if (!StringUtils.isEmpty(parserClassName)) {
      return BaseParser.getParser(parserClassName);
    }
    return null;
  }

  private String getUserAgent(HTTPSampleResult sampleResult) {
    String res = sampleResult.getRequestHeaders();
    int index = res.indexOf(USER_AGENT);
    if (index >= 0) {
      // see HTTPHC3Impl#getConnectionHeaders
      // see HTTPHC4Impl#getConnectionHeaders
      // see HTTPJavaImpl#getConnectionHeaders
      //': ' is used by JMeter to fill-in requestHeaders, see getConnectionHeaders
      final String userAgentPrefix = USER_AGENT + ": ";
      int valueStart = index + userAgentPrefix.length();
      // '\n' is used by JMeter to fill-in requestHeaders, see getConnectionHeaders. When
      // User-Agent is the last header, there's no trailing '\n' and indexOf returns -1; fall
      // back to the end of the string instead of feeding -1 into substring().
      int lineEnd = res.indexOf('\n', valueStart);
      if (lineEnd < 0) {
        lineEnd = res.length();
      }
      return res.substring(valueStart, lineEnd).trim();
    } else {
      if (LOG.isDebugEnabled()) {
        LOG.debug("No user agent extracted from requestHeaders:{}", res);
      }
      return null;
    }
  }

  private void setParentSampleSuccess(HTTPSampleResult res, boolean initialValue) {
    if (!IGNORE_FAILED_EMBEDDED_RESOURCES) {
      res.setSuccessful(initialValue);
      if (!initialValue) {
        StringBuilder detailedMessage = new StringBuilder(80);
        detailedMessage.append("Embedded resource download error:"); //$NON-NLS-1$
        for (SampleResult subResult : res.getSubResults()) {
          HTTPSampleResult httpSampleResult = (HTTPSampleResult) subResult;
          if (!httpSampleResult.isSuccessful()) {
            detailedMessage.append(httpSampleResult.getURL())
                .append(" code:") //$NON-NLS-1$
                .append(httpSampleResult.getResponseCode())
                .append(" message:") //$NON-NLS-1$
                .append(httpSampleResult.getResponseMessage())
                .append(", "); //$NON-NLS-1$
          }
        }
        res.setResponseMessage(detailedMessage.toString()); //$NON-NLS-1$
      }
    }
  }

  private static final class LazyJavaPatternCacheHolder {

    public static final LoadingCache<Pair<String, Integer>, java.util.regex.Pattern> INSTANCE =
        Caffeine
            .newBuilder()
            .maximumSize(getPropDefault("jmeter.regex.patterncache.size", 1000))
            .build(key -> {
              //noinspection MagicConstant
              return java.util.regex.Pattern.compile(key.getLeft(), key.getRight().intValue());
            });

    private LazyJavaPatternCacheHolder() {
      super();
    }

  }

  public static java.util.regex.Pattern compilePattern(String expression) {
    return compilePattern(expression, 0);
  }

  public static java.util.regex.Pattern compilePattern(String expression, int flags) {
    return LazyJavaPatternCacheHolder.INSTANCE.get(Pair.of(expression, Integer.valueOf(flags)));
  }

  private Predicate<URL> generateMatcherPredicate(String regex, String explanation,
                                                  boolean defaultAnswer) {
    if (StringUtils.isEmpty(regex)) {
      return s -> defaultAnswer;
    }
    if (USE_JAVA_REGEX) {
      try {
        java.util.regex.Pattern pattern = compilePattern(regex);
        return s -> pattern.matcher(s.toString()).matches();
      } catch (PatternSyntaxException e) {
        LOG.warn("Ignoring embedded URL {} string: {}", explanation, e.getMessage());
        return s -> defaultAnswer;
      }
    }
    try {
      Pattern pattern = JMeterUtils.getPattern(regex);
      Perl5Matcher matcher = JMeterUtils.getMatcher();
      return s -> matcher.matches(s.toString(), pattern);
    } catch (MalformedCachePatternException e) { // NOSONAR
      LOG.warn("Ignoring embedded URL {} string: {}", explanation, e.getMessage());
      return s -> defaultAnswer;
    }
  }

  private URL escapeIllegalURLCharacters(java.net.URL url) {
    if (url == null || "file".equals(url.getProtocol())) {
      return url;
    }
    try {
      return ConversionUtils.sanitizeUrl(url).toURL();
    } catch (Exception ex) { // NOSONAR
      LOG.error("Error escaping URL:'{}', message:{}", url, ex.getMessage());
      return url;
    }
  }

  @Override
  protected HTTPSampleResult downloadPageResources(final HTTPSampleResult pRes,
                                                   final HTTPSampleResult container,
                                                   final int frameDepth) {

    boolean orgSyncRequest = isSyncRequest();
    boolean interrupted = false;
    HTTPSampleResult res = pRes;
    Iterator<URL> urls = null;
    List<TestElement> samplers = new ArrayList();

    try {
      final byte[] responseData = res.getResponseData();
      if (responseData.length > 0) {  // Bug 39205
        final LinkExtractorParser parser = getParser(res);
        if (parser != null) {
          String userAgent = getUserAgent(res);
          urls = parser.getEmbeddedResourceURLs(userAgent, responseData, res.getURL(),
              res.getDataEncodingWithDefault());
        }
      }
    } catch (LinkExtractorParseException e) {
      e.printStackTrace(System.err);
      // Don't break the world just because this failed:
      res.addSubResult(detachedErrorResult(e, res));
      setParentSampleSuccess(res, false);
    }

    HTTPSampleResult lContainer = container;
    // Iterate through the URLs and download each image:
    if (urls != null && urls.hasNext()) {
      if (lContainer == null) {
        lContainer = new HTTPSampleResult(res);
        lContainer.addRawSubResult(res);
      }
      final HTTPSampleResult subres = lContainer;
      res = subres;

      // Get the URL matcher
      String allowRegex = "";
      String excludeRegex = "";
      Predicate<URL> allowPredicate = null;
      Predicate<URL> excludePredicate = null;
      try {
        allowRegex = getEmbeddedUrlRE();
        allowPredicate = generateMatcherPredicate(allowRegex, "allow", true);
        excludeRegex = getEmbededUrlExcludeRE();
        excludePredicate =
            generateMatcherPredicate(excludeRegex, "exclude", false);
      } catch (Exception ex) {
        ex.printStackTrace(System.err);
        throw ex;
      }
      // For concurrent get resources
      int maxConcurrentDownloads = CONCURRENT_POOL_SIZE; // init with default value
      boolean isConcurrentDwn = isConcurrentDwn();

      if (isConcurrentDwn) {
        try {
          maxConcurrentDownloads = Integer.parseInt(getConcurrentPool());
        } catch (NumberFormatException nfe) {
          LOG.warn("Concurrent download resources selected, "// $NON-NLS-1$
              + "but pool size value is bad. Use default value"); // $NON-NLS-1$
        }

        // if the user choose a number of parallel downloads of 1
        // no need to use another thread, do the sample on the current thread
        if (maxConcurrentDownloads == 1) {
          LOG.warn("Number of parallel downloads set to 1, (sampler name={})", getName());
          isConcurrentDwn = false;
        }
      }

      setSyncRequest(!isConcurrentDwn); // Change default from main request based on sub request

      // Deadline for waiting on a single embedded resource. 0 means "no timeout", matching JMeter
      // (ResourcesDownloader has no wait timeout and relies on per-request socket timeouts only).
      // Do not fall back to a Jetty client field that may still hold a previous sampler's timeout.
      int embeddedTimeout = getResponseTimeout();

      int fileEmbeddedIndex = 0;
      while (urls.hasNext()) {
        Object binURL = urls.next(); // See catch clause below
        try {
          URL url = (URL) binURL;
          if (url == null) {
            LOG.warn("Null URL detected (should not happen)");
          } else {
            try {
              url = escapeIllegalURLCharacters(url);
            } catch (Exception e) { // NOSONAR
              subres.addSubResult(detachedErrorResult(
                  new Exception(url.toString() + " is not a correct URI", e), subres));
              setParentSampleSuccess(subres, false);
              continue;
            }
            if (!allowPredicate.test(url)) {
              continue; // we have a pattern and the URL does not match, so skip it
            }
            if (excludePredicate.test(url)) {
              continue; // we have a pattern and the URL does not match, so skip it
            }
            try {
              url = url.toURI().normalize().toURL();
            } catch (MalformedURLException | URISyntaxException e) {
              subres.addSubResult(detachedErrorResult(
                  new Exception(url.toString() + " URI can not be normalized", e), subres));
              setParentSampleSuccess(subres, false);
              continue;
            }

            if ("file".equalsIgnoreCase(url.getProtocol())) {
              HTTP2Sampler fileSampler = newFileEmbeddedSampler(url);
              HTTPSampleResult binRes =
                  fileSampler.sample(url, HTTPConstants.GET, false, frameDepth + 1);
              if (binRes != null) {
                binRes.setSampleLabel(formatFileEmbeddedLabel(url, fileEmbeddedIndex++));
                relabelFileEmbeddedChildren(binRes);
              }
              subres.addSubResult(binRes);
              setParentSampleSuccess(subres,
                  subres.isSuccessful() && (binRes == null || binRes.isSuccessful()));
              continue;
            }

            // Honour the configured parallel-download pool size. Previously every URL on the page
            // was dispatched at once, so the setting only ever mattered for the value 1.
            if (isConcurrentDwn) {
              interrupted = awaitEmbeddedDownloadSlot(samplers, subres, maxConcurrentDownloads,
                  embeddedTimeout);
              if (interrupted) {
                break;
              }
            }

            HTTP2Sampler h2s = newHttpEmbeddedSampler();
            configureHttpEmbeddedSampler(h2s, url, isConcurrentDwn);

            HTTPSampleResult binRes = h2s.sample(
                url, HTTPConstants.GET, false, frameDepth + 1);

            if (isConcurrentDwn) {
              if (h2s.getFutureResponseListener() == null) {
                // Dispatch never started (or failed before publishing a listener): attach the error
                // result now. Queuing a sampler with a null listener used to drop it silently in
                // the drain loop.
                if (binRes != null) {
                  subres.addSubResult(binRes);
                  setParentSampleSuccess(subres,
                      subres.isSuccessful() && binRes.isSuccessful());
                }
              } else {
                samplers.add(h2s);
              }
            } else {
              // default: serial download embedded resources
              subres.addSubResult(binRes);
              setParentSampleSuccess(subres,
                  subres.isSuccessful() && (binRes == null || binRes.isSuccessful()));
            }
          }
        } catch (ClassCastException e) { // NOSONAR
          subres.addSubResult(detachedErrorResult(
              new Exception(binURL + " is not a correct URI", e), subres));
          setParentSampleSuccess(subres, false);
        }
        if (interrupted) {
          break;
        }
      }
      // Drain whatever is still in flight, in submission order, like JMeter iterates the futures
      // returned by ResourcesDownloader.invokeAllAndAwaitTermination.
      while (!interrupted && isConcurrentDwn && !samplers.isEmpty()) {
        interrupted = drainFirstEmbeddedSampler(samplers, subres, embeddedTimeout);
      }
    }
    setSyncRequest(orgSyncRequest); // Restore the default setting to main request

    if (interrupted) {
      Thread.currentThread().interrupt();
    }
    return res;
  }

  /**
   * Blocks until fewer than {@code maxConcurrentDownloads} embedded requests are still in flight,
   * so a new one can be dispatched.
   *
   * <p>Mirrors JMeter's {@code ResourcesDownloader.invokeAllAndAwaitTermination}, which keeps at
   * most that many tasks running and starts the next one as soon as *any* of them completes.
   * Waiting on the oldest request instead would leave the other slots idle for as long as it takes
   * that one to finish, turning a slow resource into a stall for the whole page.
   *
   * <p>Requests that already completed stay queued: results are consumed separately, in submission
   * order, so the reported sub-results keep matching the order the resources appear in the page.
   *
   * @return whether the wait was interrupted, in which case pending requests were aborted and the
   *         queue cleared.
   */
  private boolean awaitEmbeddedDownloadSlot(List<TestElement> samplers, HTTPSampleResult subres,
                                            int maxConcurrentDownloads, int embeddedTimeout) {
    long waitStartedAt = System.currentTimeMillis();
    while (true) {
      // Independent of slot accounting: harvest what is already finished so responses are not left
      // buffered in the queue for the rest of the page. Never blocks on the head.
      collectFinishedEmbeddedResults(samplers, subres);
      if (countInFlightEmbeddedRequests(samplers) < maxConcurrentDownloads) {
        return false;
      }
      // Without a deadline here, a full pool of stalled requests freezes dispatch forever even when
      // the user configured a response timeout - the drain timeout only runs after every URL has
      // been queued, which never happens if we cannot free a slot.
      if (embeddedTimeout > 0
          && (System.currentTimeMillis() - waitStartedAt) >= embeddedTimeout) {
        LOG.warn("Timeout after {}ms waiting for an embedded download slot; failing in-flight "
            + "resources and freeing slots so remaining URLs can still be dispatched",
            embeddedTimeout);
        // Fail only what is already in flight. Returning false (not interrupted) lets the URL loop
        // continue — JMeter keeps scheduling until the list is exhausted rather than abandoning
        // undispatched embeds.
        failPendingEmbeddedRequestsWithTimeout(samplers, subres);
        return false;
      }
      try {
        Thread.sleep(EMBEDDED_POLL_INTERVAL_MILLIS);
      } catch (InterruptedException e) {
        abortPendingEmbeddedRequests(samplers);
        return true;
      }
    }
  }

  /**
   * Turns the head of {@code samplers} into a sub-result and dequeues it. The caller must have
   * established that its request finished.
   */
  private void consumeFirstEmbeddedSampler(List<TestElement> samplers, HTTPSampleResult subres) {
    HTTP2Sampler embeddedSampler = (HTTP2Sampler) samplers.get(0);
    URL processedUrl = resolveEmbeddedResourceUrl(embeddedSampler);
    LOG.debug("Embedded resource finished, re-sampling with that data {}",
        processedUrl != null ? processedUrl : "unknown");
    // Call sample(url, …, depth) directly — not public sample() — so the label stays the URL (or
    // rename policy) and frame depth matches what was used at dispatch, as JMeter's ASyncSample
    // does.
    HTTPSampleResult binRes;
    if (processedUrl != null) {
      binRes = embeddedSampler.sample(processedUrl, HTTPConstants.GET, false,
          embeddedSampler.pendingCompletionDepth > 0
              ? embeddedSampler.pendingCompletionDepth
              : 1);
    } else {
      binRes = (HTTPSampleResult) embeddedSampler.sample();
    }
    samplers.remove(0);
    mergeEmbeddedCookiesIntoParent(embeddedSampler);
    subres.addSubResult(binRes);
    setParentSampleSuccess(subres,
        subres.isSuccessful() && (binRes == null || binRes.isSuccessful()));
  }

  /**
   * Consumes every already-finished resource at the head of the queue, without ever waiting.
   *
   * <p>Freeing a concurrency slot and collecting a result are deliberately separate: a slot is free
   * as soon as its download finishes (see {@link #countInFlightEmbeddedRequests}), so a slow first
   * resource never holds back the dispatch of the rest. But nothing used to collect until the whole
   * page had been dispatched, which left every finished response buffered in the queue in the
   * meantime. Draining here keeps that buffer as short as the head allows, while sub-results still
   * come out in the order the resources appear in the page.
   */
  private void collectFinishedEmbeddedResults(List<TestElement> samplers,
                                              HTTPSampleResult subres) {
    while (!samplers.isEmpty()) {
      HTTP2FutureResponseListener listener =
          ((HTTP2Sampler) samplers.get(0)).getFutureResponseListener();
      if (listener == null) {
        // Never dispatched, so no completion can arrive: drop it rather than block the queue on it.
        LOG.debug("Embedded resource has no pending request, dropping it from the queue");
        samplers.remove(0);
        continue;
      }
      if (!listener.isDone() && !listener.isCancelled()) {
        return;
      }
      consumeFirstEmbeddedSampler(samplers, subres);
    }
  }

  private int countInFlightEmbeddedRequests(List<TestElement> samplers) {
    int inFlight = 0;
    for (TestElement element : samplers) {
      HTTP2FutureResponseListener listener =
          ((HTTP2Sampler) element).getFutureResponseListener();
      if (listener != null && !listener.isDone() && !listener.isCancelled()) {
        inFlight++;
      }
    }
    return inFlight;
  }

  /**
   * Aborts whatever is still in flight and empties the queue, the way JMeter cancels the futures it
   * submitted when the drain is interrupted (bug 51925), so a stopped test does not leak requests.
   */
  private void abortPendingEmbeddedRequests(List<TestElement> samplers) {
    for (TestElement element : samplers) {
      // Cancels a request still in flight and gives back the child's hold on its client, which
      // would otherwise keep that client from ever being evicted.
      ((HTTP2Sampler) element).clearPendingSampleState();
    }
    samplers.clear();
  }

  /**
   * Waits for the first still-pending embedded resource in {@code samplers}, appends its result to
   * {@code subres} and dequeues it. Always dequeues, so the caller's loop makes progress on every
   * call.
   *
   * @param embeddedTimeout how long to wait for this one resource, or 0 to wait indefinitely (see
   *                        {@link #downloadPageResources} on why 0 matches JMeter).
   * @return whether the wait was interrupted, in which case the queue has been cleared.
   */
  private boolean drainFirstEmbeddedSampler(List<TestElement> samplers, HTTPSampleResult subres,
                                            int embeddedTimeout) {
    HTTP2Sampler embeddedSampler = (HTTP2Sampler) samplers.get(0);
    HTTP2FutureResponseListener listener = embeddedSampler.getFutureResponseListener();
    if (listener == null) {
      // The request was never dispatched (the async send threw), so no completion can ever arrive.
      // Dequeue it: leaving it at the head made the caller re-select it forever without sleeping.
      LOG.debug("Embedded resource has no pending request, dropping it from the queue");
      samplers.remove(0);
      return false;
    }

    // Measured per resource, from when its request was dispatched, so it lines up with the deadline
    // the request itself carries. Timing from the moment this resource reaches the head of the
    // queue instead would grant it a fresh full timeout on top of however long it already waited;
    // timing the whole page from a single start (as this used to) went the other way and expired
    // resources that had in fact completed normally.
    // Monotonic: a wall clock that steps back mid-page would hold a resource past its timeout, and
    // one that steps forward would expire a resource that is still well within it.
    long startNanos = embeddedAttemptStartNanos(embeddedSampler);
    while (true) {
      if (listener.isDone() || listener.isCancelled()) {
        consumeFirstEmbeddedSampler(samplers, subres);
        return false;
      }
      try {
        Thread.sleep(EMBEDDED_POLL_INTERVAL_MILLIS);
      } catch (InterruptedException e) {
        abortPendingEmbeddedRequests(samplers);
        return true;
      }
      if (embeddedTimeout > 0
          && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos) >= embeddedTimeout) {
        String pendingUrl = listener.getRequest() != null
            ? listener.getRequest().getURI().toString()
            : "unknown";
        LOG.warn("Timeout after {}ms waiting for embedded resource {}", embeddedTimeout,
            pendingUrl);
        // Dequeue and abort before returning: without this the caller re-selects the same head, and
        // aborting is what releases the underlying Jetty request instead of leaking it. Report the
        // failure against this resource's URL (as JMeter does for a socket timeout), not as a clone
        // of the page container.
        samplers.remove(0);
        listener.cancel(true);
        subres.addSubResult(embeddedTimeoutErrorResult(embeddedSampler, startNanos));
        // After the result, which reads the listener: gives back the child's hold on its client.
        embeddedSampler.clearPendingSampleState();
        setParentSampleSuccess(subres, false);
        return false;
      }
    }
  }

  @Override
  public void iterationStart(LoopIterationEvent iterEvent) {
    // Per-sample fields only. With same_user_on_next_iteration=true the Jetty clients in
    // CONNECTIONS, Alt-Svc / H1-only / H2C caches, auth fingerprints and buffer pools must survive
    // across iterations — recreating them every loop would dominate fast iterations. New-user
    // resets go through clearUserStores() below (JMeter clears CookieManager itself).
    clearPendingSampleState();
    JMeterVariables jMeterVariables = JMeterContextService.getContext().getVariables();
    if (!jMeterVariables.isSameUserOnNextIteration()) {
      clearUserStores();
    }
  }

  /**
   * Drops any in-flight or completed-but-uncollected async listener / result retained on this
   * sampler. Used from iteration boundaries, thread end, and controller abort paths so a discarded
   * exchange cannot keep an unlimited Jetty body (or SampleResult) alive until the next sample.
   */
  public void clearPendingSampleState() {
    if (this.asyncListener != null) {
      if (!this.asyncListener.isDone() && !this.asyncListener.isCancelled()) {
        // Must abort the exchange; only releasing buffers on a live request races Jetty I/O.
        this.asyncListener.cancel(true);
      } else {
        this.asyncListener.releaseAfterSampleMaterialised();
      }
    }
    this.asyncListener = null;
    releaseAsyncClient();
    this.result = null;
    this.pendingCompletionDepth = 0;
    restoreSuppressedPreProcessors();
  }

  /**
   * Clears pre-processors and timers from the {@link SamplePackage} before the async completion
   * pass so JMeter does not run them twice.
   */
  public void suppressPreProcessorsOnce() {
    if (suppressedSamplePackage != null) {
      return;
    }
    try {
      JMeterThread thread = JMeterContextService.getContext().getThread();
      if (thread == null) {
        return;
      }
      Field compilerField = JMeterThread.class.getDeclaredField("compiler");
      compilerField.setAccessible(true);
      TestCompiler compiler = (TestCompiler) compilerField.get(thread);
      if (compiler == null) {
        return;
      }
      SamplePackage pack = getSamplePackageFromCompiler(compiler);
      if (pack == null) {
        LOG.debug(
            "No SamplePackage found for sampler={}, skipping async completion suppression",
            getName());
        return;
      }
      boolean suppressed = false;
      List<PreProcessor> currentPre = pack.getPreProcessors();
      if (currentPre != null && !currentPre.isEmpty()) {
        suppressedPreProcessors = new ArrayList<>(currentPre);
        currentPre.clear();
        suppressed = true;
      }
      List<Timer> currentTimers = pack.getTimers();
      if (currentTimers != null && !currentTimers.isEmpty()) {
        suppressedTimers = new ArrayList<>(currentTimers);
        currentTimers.clear();
        suppressed = true;
      }
      if (suppressed) {
        suppressedSamplePackage = pack;
        LOG.debug("Pre-processors/timers suppressed for async completion run (sampler={})",
            getName());
      }
    } catch (Exception e) {
      LOG.debug("Failed to suppress pre-processors/timers for async completion", e);
    }
  }

  private SamplePackage getSamplePackageFromCompiler(TestCompiler compiler) {
    try {
      Field mapField = TestCompiler.class.getDeclaredField("samplerConfigMap");
      mapField.setAccessible(true);
      Map<?, SamplePackage> map = (Map<?, SamplePackage>) mapField.get(compiler);
      return map != null ? map.get(this) : null;
    } catch (Exception e) {
      LOG.debug("Failed to access samplerConfigMap for pre-processor suppression", e);
      return null;
    }
  }

  private void restoreSuppressedPreProcessors() {
    if (suppressedSamplePackage == null) {
      return;
    }
    try {
      if (suppressedPreProcessors != null) {
        List<PreProcessor> currentPre = suppressedSamplePackage.getPreProcessors();
        if (currentPre != null) {
          currentPre.clear();
          currentPre.addAll(suppressedPreProcessors);
        }
      }
      if (suppressedTimers != null) {
        List<Timer> currentTimers = suppressedSamplePackage.getTimers();
        if (currentTimers != null) {
          currentTimers.clear();
          currentTimers.addAll(suppressedTimers);
        }
      }
      LOG.debug("Pre-processors/timers restored after async completion (sampler={})", getName());
    } finally {
      suppressedPreProcessors = null;
      suppressedTimers = null;
      suppressedSamplePackage = null;
    }
  }

  private void closeConnections() {
    Map<HTTP2ClientKey, HTTP2JettyClient> clients = CONNECTIONS.get();
    for (HTTP2JettyClient client : clients.values()) {
      try {
        client.stop();
      } catch (InterruptedException e) {
        // JMeter Stop interrupts the thread before threadFinished; Jetty shutdown is interruptible.
        Thread.currentThread().interrupt();
        LOG.debug("Interrupted while closing BlazeMeter HTTP connection (test stopped)");
      } catch (Exception e) {
        if (HTTP2JettyClient.isExpectedShutdownException(e)) {
          LOG.debug("BlazeMeter HTTP connection closed during test stop: {}", e.toString());
        } else {
          LOG.error("Error while closing connection", e);
        }
      }
    }
    clients.clear();
    // Drop the ThreadLocal entry itself so the empty map is not retained until the next get().
    CONNECTIONS.remove();
  }

  private void dump() {
    Map<HTTP2ClientKey, HTTP2JettyClient> clients = CONNECTIONS.get();
    for (HTTP2JettyClient client : clients.values()) {
      try {
        LOG.debug(client.dump());
      } catch (Exception e) {
        LOG.error("Error while dumping BlazeMeter HTTP client state", e);
      }
    }
  }

  @Override
  public void testStarted() {
    super.testStarted();
    synchronized (TEST_END_WAIT_LOCK) {
      testEndWaitDeadlineNanos = NO_TEST_END_WAIT_DEADLINE;
    }
  }

  @Override
  public void testEnded() {
    super.testEnded();
    long remainingMillis = remainingTestEndWaitMillis();
    if (remainingMillis > 0) {
      awaitEvictedClientsStopped(remainingMillis);
    }
    HTTP2JettyClient.clearStaticProtocolCaches();
    System.gc(); // Force free memory
  }

  @Override
  public void threadFinished() {
    clearPendingSampleState();
    if (dumpAtThreadEnd) {
      dump();
    }
    closeConnections();
  }

  /**
   * New-user iteration reset, matching what JMeter itself drops when "Same user on each iteration"
   * is unchecked: cookies and cache (JMeter's own managers), the authentication state, and the
   * connections, so the next iteration opens a new one. Jetty's byte buffer pool is deliberately
   * left alone: buffers are reset on release so they carry no user state, and clearing a live pool
   * corrupts it - see {@link HTTP2JettyClient#closeIdleConnections()}.
   */
  private void clearUserStores() {
    Map<HTTP2ClientKey, HTTP2JettyClient> clients = CONNECTIONS.get();
    for (HTTP2JettyClient client : clients.values()) {
      try {
        client.clearCookies();
        client.clearAuthenticationResults();
        client.clearAuthentications();
        if (RESET_STATE_ON_THREAD_GROUP_ITERATION) {
          client.closeIdleConnections();
        }
      } catch (Exception e) {
        LOG.error("Error while cleaning user store", e);
      }
    }
    HTTP2JettyClient.pruneExpiredProtocolCaches();
  }

  private static final class HTTP2ClientKey {

    private final String target;
    private final boolean hasProxy;
    private final String proxyScheme;
    private final String proxyHost;
    private final int proxyPort;
    private final String profileKey;

    private HTTP2ClientKey(URL url, boolean hasProxy, String proxyScheme, String proxyHost,
                           int proxyPort, String profileKey) {
      this.target = url.getProtocol() + "://" + url.getAuthority();
      this.hasProxy = hasProxy;
      this.proxyScheme = proxyScheme;
      this.proxyHost = proxyHost;
      this.proxyPort = proxyPort;
      this.profileKey = profileKey;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) {
        return true;
      }
      if (o == null || getClass() != o.getClass()) {
        return false;
      }
      HTTP2ClientKey that = (HTTP2ClientKey) o;
      return hasProxy == that.hasProxy &&
          proxyPort == that.proxyPort &&
          target.equals(that.target) &&
          proxyScheme.equals(that.proxyScheme) &&
          proxyHost.equals(that.proxyHost) &&
          profileKey.equals(that.profileKey);
    }

    @Override
    public int hashCode() {
      return Objects.hash(target, hasProxy, proxyScheme, proxyHost, proxyPort, profileKey);
    }
  }
}
