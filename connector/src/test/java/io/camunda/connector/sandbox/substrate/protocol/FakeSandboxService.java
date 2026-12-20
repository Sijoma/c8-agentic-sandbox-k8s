package io.camunda.connector.sandbox.substrate.protocol;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** In-memory {@link SandboxService} that records what the connector asked of it. */
public class FakeSandboxService implements SandboxService {

  public final List<String> events = new ArrayList<>();
  final Map<String, String> handleByKey = new HashMap<>();
  final Map<String, FakeSandbox> byHandle = new HashMap<>();
  public final Set<String> gone = new HashSet<>();
  private int created;

  /** What the next command does; defaults to exit 0 with no output. */
  public BiFunction<String, Long, CommandOutcome> commands = (command, timeout) -> new CommandOutcome(0, "", false, false);

  @Override
  public Sandbox create(String requestKey) {
    events.add("create " + requestKey);
    String handle = handleByKey.computeIfAbsent(requestKey, key -> "handle-" + (++created));
    if (gone.contains(handle)) {
      throw new SandboxGoneException(handle);
    }
    return byHandle.computeIfAbsent(handle, FakeSandbox::new);
  }

  @Override
  public Sandbox open(String handle) {
    events.add("open " + handle);
    FakeSandbox sandbox = byHandle.get(handle);
    if (sandbox == null || gone.contains(handle)) {
      throw new SandboxGoneException(handle);
    }
    return sandbox;
  }

  @Override
  public void terminate(String handle) {
    events.add("terminate " + handle);
    gone.add(handle);
  }

  @Override
  public String end(String requestKey) {
    events.add("end " + requestKey);
    String handle = handleByKey.get(requestKey);
    if (handle != null) {
      gone.add(handle);
    }
    return handle;
  }

  public FakeSandbox sandbox(String handle) {
    return byHandle.get(handle);
  }

  public final class FakeSandbox implements Sandbox {
    private final String handle;
    public final Map<String, byte[]> files = new HashMap<>();
    final Set<String> directories = new HashSet<>();
    final Set<String> rejected = new HashSet<>();
    final Map<String, Long> reportedSizes = new HashMap<>();
    boolean goneAfterCommand;

    FakeSandbox(String handle) {
      this.handle = handle;
    }

    @Override
    public String handle() {
      return handle;
    }

    @Override
    public void write(String path, byte[] content) {
      checkLive();
      events.add("write " + path);
      if (rejected.contains(path)) {
        throw new PathRejectedException(path);
      }
      files.put(path, content);
    }

    @Override
    public CommandOutcome exec(String command, long timeoutSeconds) {
      checkLive();
      events.add("exec " + command + " " + timeoutSeconds + "s");
      CommandOutcome outcome = commands.apply(command, timeoutSeconds);
      if (goneAfterCommand) {
        gone.add(handle);
      }
      return outcome;
    }

    @Override
    public FileStat stat(String path) {
      checkLive();
      events.add("stat " + path);
      if (rejected.contains(path)) {
        return new FileStat.Rejected();
      }
      if (directories.contains(path)) {
        return new FileStat.NotAFile();
      }
      byte[] content = files.get(path);
      if (content == null) {
        return new FileStat.Missing();
      }
      return new FileStat.RegularFile(reportedSizes.getOrDefault(path, (long) content.length));
    }

    @Override
    public ReadOutcome read(String path) {
      checkLive();
      events.add("read " + path);
      byte[] content = files.get(path);
      return content == null ? new ReadOutcome.Missing() : new ReadOutcome.Content(content);
    }

    private void checkLive() {
      if (gone.contains(handle)) {
        throw new SandboxGoneException(handle);
      }
    }
  }
}
