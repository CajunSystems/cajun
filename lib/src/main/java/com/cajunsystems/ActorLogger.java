package com.cajunsystems;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.helpers.AbstractLogger;
import org.slf4j.spi.LocationAwareLogger;

/**
 * Logger that prefixes every message with an actor's ID and writes to the logger of the actor's
 * class.
 * <p>
 * Logging backends keep every named logger for the life of the JVM, so naming one after each actor
 * leaks it and makes each spawn slower than the last. Instances of this class are not registered
 * anywhere and go away with the actor.
 */
final class ActorLogger extends AbstractLogger {

    private static final long serialVersionUID = 1L;
    // The frame below which the backend finds the real call site
    private static final String FQCN = AbstractLogger.class.getName();

    private final transient Logger delegate;
    private final transient String prefix;

    ActorLogger(Class<?> actorClass, String actorId) {
        this.delegate = LoggerFactory.getLogger(actorClass);
        this.name = delegate.getName();
        // Escaped so that braces in an ID are not taken for argument placeholders
        this.prefix = "[" + actorId.replace("{}", "\\{}") + "] ";
    }

    @Override
    protected String getFullyQualifiedCallerName() {
        return FQCN;
    }

    @Override
    protected void handleNormalizedLoggingCall(Level level, Marker marker, String msg, Object[] args, Throwable t) {
        String message = prefix + msg;
        if (delegate instanceof LocationAwareLogger locationAware) {
            locationAware.log(marker, FQCN, level.toInt(), message, args, t);
        } else {
            delegate.makeLoggingEventBuilder(level).addMarker(marker).setCause(t).log(message, args);
        }
    }

    @Override public boolean isTraceEnabled() { return delegate.isTraceEnabled(); }
    @Override public boolean isTraceEnabled(Marker marker) { return delegate.isTraceEnabled(marker); }
    @Override public boolean isDebugEnabled() { return delegate.isDebugEnabled(); }
    @Override public boolean isDebugEnabled(Marker marker) { return delegate.isDebugEnabled(marker); }
    @Override public boolean isInfoEnabled() { return delegate.isInfoEnabled(); }
    @Override public boolean isInfoEnabled(Marker marker) { return delegate.isInfoEnabled(marker); }
    @Override public boolean isWarnEnabled() { return delegate.isWarnEnabled(); }
    @Override public boolean isWarnEnabled(Marker marker) { return delegate.isWarnEnabled(marker); }
    @Override public boolean isErrorEnabled() { return delegate.isErrorEnabled(); }
    @Override public boolean isErrorEnabled(Marker marker) { return delegate.isErrorEnabled(marker); }
}
