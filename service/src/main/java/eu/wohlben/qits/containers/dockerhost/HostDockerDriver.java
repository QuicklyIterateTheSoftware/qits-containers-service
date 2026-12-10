package eu.wohlben.qits.containers.dockerhost;

import eu.wohlben.qits.containers.driver.ContainersTimeouts;
import eu.wohlben.qits.containers.driver.DockerContainersDriver;
import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.spec.ContainerLabels;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * qits-containers-driver's {@link DockerContainersDriver}, with the one listing this service needs
 * whole read whole.
 *
 * <p><b>The dangling volume listing is read under the listing bound, not the short one</b>
 * (qits-3711). The driver reads {@code volume ls -q -f dangling=true} through its generic line
 * reader, which keeps only the last {@link ContainersTimeouts#SHORT_MAX_CHARS} characters of the
 * output and does not look at whether it truncated: a 64-hex anonymous name plus its newline is 65
 * characters, so the collection saw at most about 123 volumes — the alphabetical TAIL of the
 * listing, with a half name at its front — while the live host held 1,225 dangling ones. The
 * anonymous volumes sorting before that tail were never candidates, so nothing ever collected them.
 *
 * <p>Here the listing is read under {@link ContainersTimeouts#LISTING_MAX_CHARS} (roughly 7,800
 * anonymous names). Should even that truncate, the first line — the one the tail bound may have cut
 * in half — is dropped and the rest is used, with a warning: every name in this listing is only a
 * <em>candidate</em> that is inspected and classified before anything happens to it, so a partial
 * listing costs a slower collection, never a wrong removal, and each run shrinks what is left. A
 * listing docker did not answer at all degrades to empty, the seam's rule for a candidate listing.
 *
 * <p>The proper home of this fix is the driver itself, whose line reader caps every listing it
 * serves the same way; until it carries one, this override is what makes the collection whole.
 */
public class HostDockerDriver extends DockerContainersDriver {

  private static final Logger LOG = Logger.getLogger(HostDockerDriver.class);

  /** One docker CLI call — {@link ContainerProcess#run} in production, a script in the suite. */
  @FunctionalInterface
  interface DockerCommand {
    ContainerProcess.Result run(List<String> argv, Duration timeout, int maxChars);
  }

  private final String runtime;
  private final DockerCommand docker;

  HostDockerDriver(
      String runtime, Supplier<String> socketGroup, Path dockerConfigDir, DockerCommand docker) {
    super(runtime, ContainerLabels.NS, socketGroup, dockerConfigDir);
    this.runtime = runtime;
    this.docker = docker;
  }

  HostDockerDriver(String runtime, Supplier<String> socketGroup, Path dockerConfigDir) {
    this(
        runtime,
        socketGroup,
        dockerConfigDir,
        (argv, timeout, maxChars) -> ContainerProcess.run(null, argv, timeout, maxChars));
  }

  @Override
  public List<String> listDanglingVolumes(Duration timeout) {
    ContainerProcess.Result result =
        docker.run(
            DockerArgv.volumeLsDangling(runtime), timeout, ContainersTimeouts.LISTING_MAX_CHARS);
    if (result.exitCode() != 0 || result.timedOut()) {
      LOG.warnf(
          "Could not read the dangling volume listing, so it is read as empty: %s",
          brief(result.output()));
      return List.of();
    }
    List<String> names =
        (result.output() == null ? "" : result.output())
            .lines()
            .map(String::strip)
            .filter(line -> !line.isEmpty())
            .toList();
    if (result.truncated() && !names.isEmpty()) {
      LOG.warnf(
          "The dangling volume listing outgrew %d characters; collecting the %d whole names that"
              + " were read, the rest on a later run",
          ContainersTimeouts.LISTING_MAX_CHARS, names.size() - 1);
      return names.subList(1, names.size());
    }
    return names;
  }

  private static String brief(String output) {
    String text = output == null ? "" : output.strip().replaceAll("\\p{Cntrl}", " ");
    return text.length() > 400 ? text.substring(0, 400) + "..." : text;
  }
}
