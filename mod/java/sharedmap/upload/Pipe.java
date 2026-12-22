package sharedmap.upload;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.Flow;

/**
 * What goes up a stream: buffers that wait here until the HTTP client asks for them. Holding them
 * is the point, since the client asks only once the stream is open, and only as fast as HTTP/2's
 * flow control lets it send. Taking from several threads is safe; it has one subscriber.
 */
final class Pipe implements Flow.Publisher<ByteBuffer> {
  /** How many may wait before {@link #put} waits too. */
  private static final int MOST_WAITING = 32;

  private final Object lock = new Object();
  private final ArrayDeque<ByteBuffer> waiting = new ArrayDeque<>();
  private Optional<Flow.Subscriber<? super ByteBuffer>> reader = Optional.empty();
  private long wanted;
  private boolean closed;
  private boolean ended;
  private boolean draining;
  private boolean again;

  @Override
  public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
    synchronized (lock) {
      if (reader.isPresent()) {
        subscriber.onSubscribe(new Nothing());
        subscriber.onError(new IllegalStateException("one reader only"));
        return;
      }
      reader = Optional.of(subscriber);
    }
    subscriber.onSubscribe(new Asking());
    drain();
  }

  /**
   * Adds one buffer, waiting while many do.
   *
   * @return false if the pipe is closed, and the buffer won't go
   */
  boolean put(ByteBuffer b) throws InterruptedException {
    synchronized (lock) {
      while (waiting.size() >= MOST_WAITING && !closed) {
        lock.wait();
      }
      if (closed) {
        return false;
      }
      waiting.add(b);
    }
    drain();
    return true;
  }

  boolean isClosed() {
    synchronized (lock) {
      return closed;
    }
  }

  /** Nothing more goes in. What waits still goes, then the stream's sending half ends. */
  void close() {
    synchronized (lock) {
      closed = true;
      lock.notifyAll();
    }
    drain();
  }

  private void drain() {
    synchronized (lock) {
      if (draining) {
        again = true;
        return;
      }
      draining = true;
    }
    while (true) {
      Optional<ByteBuffer> next = Optional.empty();
      boolean end = false;
      Flow.Subscriber<? super ByteBuffer> to;
      synchronized (lock) {
        if (reader.isEmpty()) {
          draining = false;
          return;
        }
        to = reader.get();
        if (wanted > 0 && !waiting.isEmpty()) {
          next = Optional.of(waiting.remove());
          wanted--;
          lock.notifyAll();
        } else if (waiting.isEmpty() && closed && !ended) {
          ended = true;
          end = true;
        } else if (again) {
          again = false;
          continue;
        } else {
          draining = false;
          return;
        }
      }
      if (next.isPresent()) {
        to.onNext(next.get());
      } else if (end) {
        to.onComplete();
      }
    }
  }

  private final class Asking implements Flow.Subscription {
    @Override
    public void request(long n) {
      synchronized (lock) {
        wanted = n <= 0 || wanted + n < 0 ? Long.MAX_VALUE : wanted + n;
      }
      drain();
    }

    @Override
    public void cancel() {
      synchronized (lock) {
        closed = true;
        ended = true;
        waiting.clear();
        lock.notifyAll();
      }
    }
  }

  private static final class Nothing implements Flow.Subscription {
    @Override
    public void request(long n) {}

    @Override
    public void cancel() {}
  }
}
