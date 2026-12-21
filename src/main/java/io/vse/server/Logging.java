package io.vse.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Log output and request correlation.
 *
 * <p>Every HTTP request gets an id: the caller's {@code X-Request-Id} when it is a short token,
 * otherwise a generated one. The id is echoed in the response, set for the handling thread so
 * every log line written while serving the request carries it, and included in error bodies.
 *
 * <p>{@code --log-format json} writes one JSON object per line ({@code ts, level, logger,
 * message, request_id, fields, error}). Log lines never contain credentials: the server logs
 * paths without query strings and never logs request headers or bodies.
 */
public final class Logging {

  /** Logger for one line per request when {@code --access-log true}. */
  public static final String ACCESS_LOGGER = "io.vse.access";

  private static final ThreadLocal<String> REQUEST_ID = new ThreadLocal<>();
  private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

  private Logging() {}

  /** Configures the root handlers: {@code text} (the JDK default) or {@code json}. */
  public static void configure(String format) {
    String f = format == null ? "text" : format.toLowerCase(Locale.ROOT);
    Logger root = Logger.getLogger("");
    switch (f) {
      case "text" -> { }
      case "json" -> {
        Handler[] handlers = root.getHandlers();
        if (handlers.length == 0) {
          root.addHandler(new ConsoleHandler());
          handlers = root.getHandlers();
        }
        for (Handler h : handlers) {
          h.setFormatter(new JsonFormatter());
        }
      }
      default -> throw new IllegalArgumentException("--log-format must be text or json, not ["
          + format + "]");
    }
  }

  /** The caller's id when it is a token of at most 128 safe characters; otherwise a new one. */
  static String requestId(String supplied) {
    if (supplied != null && VALID_ID.matcher(supplied).matches()) {
      return supplied;
    }
    ThreadLocalRandom r = ThreadLocalRandom.current();
    return String.format(Locale.ROOT, "%016x", r.nextLong());
  }

  static void setRequestId(String id) {
    if (id == null) {
      REQUEST_ID.remove();
    } else {
      REQUEST_ID.set(id);
    }
  }

  /** The id of the request this thread is serving, or null. */
  public static String currentRequestId() {
    return REQUEST_ID.get();
  }

  /** One JSON object per line. A single {@code Map} parameter becomes {@code fields}. */
  public static final class JsonFormatter extends Formatter {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String format(LogRecord r) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("ts", Instant.ofEpochMilli(r.getMillis()).toString());
      m.put("level", level(r.getLevel()));
      m.put("logger", r.getLoggerName());
      Object[] params = r.getParameters();
      if (params != null && params.length == 1 && params[0] instanceof Map<?, ?> fields) {
        m.put("message", r.getMessage().replace("{0}", "").trim());
        m.put("fields", fields);
      } else {
        m.put("message", formatMessage(r));
      }
      String id = REQUEST_ID.get();
      if (id != null) {
        m.put("request_id", id);
      }
      if (r.getThrown() != null) {
        StringWriter sw = new StringWriter();
        r.getThrown().printStackTrace(new PrintWriter(sw));
        m.put("error", r.getThrown().toString());
        m.put("stack", sw.toString());
      }
      try {
        return JSON.writeValueAsString(m) + System.lineSeparator();
      } catch (JsonProcessingException e) {
        return "{\"level\":\"ERROR\",\"message\":\"unformattable log record\"}"
            + System.lineSeparator();
      }
    }

    private static String level(Level l) {
      int v = l.intValue();
      return v >= Level.SEVERE.intValue() ? "ERROR" : v >= Level.WARNING.intValue() ? "WARN"
          : v >= Level.INFO.intValue() ? "INFO" : v >= Level.FINE.intValue() ? "DEBUG" : "TRACE";
    }
  }
}
