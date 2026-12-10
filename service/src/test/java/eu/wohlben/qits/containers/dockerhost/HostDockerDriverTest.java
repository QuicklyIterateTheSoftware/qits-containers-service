package eu.wohlben.qits.containers.dockerhost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.ContainersTimeouts;
import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link HostDockerDriver}'s dangling volume listing against a scripted docker CLI (qits-3711): the
 * whole listing, under the listing bound, and the two ways it can come back short.
 */
class HostDockerDriverTest {

  private final List<List<String>> argvs = new ArrayList<>();
  private final List<Integer> bounds = new ArrayList<>();

  private HostDockerDriver answering(ContainerProcess.Result result) {
    return new HostDockerDriver(
        "docker",
        () -> "",
        null,
        (argv, timeout, maxChars) -> {
          argvs.add(argv);
          bounds.add(maxChars);
          return result;
        });
  }

  private static List<String> anonymousNames(int count) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      names.add(String.format("%064x", i));
    }
    return names;
  }

  @Test
  public void everyDanglingVolumeIsListedNotOnlyTheTailOfTheOutput() {
    // The live host's count. 1,225 names are about 80 KB, ten times the short bound the driver's
    // own line reader keeps the tail of.
    List<String> names = anonymousNames(1225);
    names.add("qits-maven-seed");
    String output = String.join("\n", names) + "\n";
    assertTrue(output.length() > ContainersTimeouts.SHORT_MAX_CHARS);

    List<String> listed =
        answering(new ContainerProcess.Result(0, output, false, false))
            .listDanglingVolumes(Duration.ofSeconds(30));

    assertEquals(names, listed);
    assertEquals(
        List.of(List.of("docker", "volume", "ls", "-q", "--filter", "dangling=true")), argvs);
    assertEquals(List.of(ContainersTimeouts.LISTING_MAX_CHARS), bounds);
  }

  @Test
  public void aListingThatStillTruncatedDropsItsHalfNameAndKeepsTheRest() {
    List<String> names = anonymousNames(3);
    String output = "455df08d2b\n" + String.join("\n", names) + "\n";

    List<String> listed =
        answering(new ContainerProcess.Result(0, output, false, true))
            .listDanglingVolumes(Duration.ofSeconds(30));

    assertEquals(names, listed);
  }

  @Test
  public void aListingDockerDidNotAnswerIsEmpty() {
    assertEquals(
        List.of(),
        answering(new ContainerProcess.Result(1, "Cannot connect to the Docker daemon", false, false))
            .listDanglingVolumes(Duration.ofSeconds(30)));
    assertEquals(
        List.of(),
        answering(new ContainerProcess.Result(-1, "", true, false))
            .listDanglingVolumes(Duration.ofSeconds(30)));
  }

  @Test
  public void theProducedDriverIsTheOneThatReadsTheListingWhole() {
    assertTrue(DriverProducer.driver("docker", () -> "", null) instanceof HostDockerDriver);
  }
}
