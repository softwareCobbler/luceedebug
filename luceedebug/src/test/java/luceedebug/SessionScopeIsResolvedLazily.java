package luceedebug;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.debug.launch.DSPLauncher;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.github.dockerjava.api.DockerClient;
import com.google.api.client.http.GenericUrl;
import com.google.api.client.http.HttpResponse;
import com.google.api.client.http.javanet.NetHttpTransport;

import luceedebug.testutils.DapUtils;
import luceedebug.testutils.DockerUtils;
import luceedebug.testutils.DockerUtils.HostPortBindings;
import luceedebug.testutils.LuceeUtils;
import luceedebug.testutils.TestParams.LuceeAndDockerInfo;

/**
 * Stopping in a frame must not initialise the session scope of an application with sessionmanagement enabled
 * (that would run onSessionStart, etc.). It should only be initialised once a debugger asks for the frame's scopes.
 */
class SessionScopeIsResolvedLazily {
    @ParameterizedTest
    @MethodSource("luceedebug.testutils.TestParams#getLuceeAndDockerInfo")
    void a(LuceeAndDockerInfo dockerInfo) throws Throwable {
        final DockerClient dockerClient = DockerUtils.getDefaultDockerClient();

        final String imageID = DockerUtils
            .buildOrGetImage(dockerClient, dockerInfo.dockerFile)
            .getImageID();

        final String containerID = DockerUtils
            .getFreshDefaultContainer(
                dockerClient,
                imageID,
                dockerInfo.luceedebugProjectRoot.toFile(),
                dockerInfo.getTestWebRoot("session_scope_is_resolved_lazily"),
                new int[][]{
                    new int[]{8888,8888},
                    new int[]{10000,10000}
                }
            )
            .getContainerID();

        dockerClient
            .startContainerCmd(containerID)
            .exec();

        HostPortBindings portBindings = DockerUtils.getPublishedHostPortBindings(dockerClient, containerID);

        try {
            LuceeUtils.pollForServerIsActive("http://localhost:" + portBindings.http + "/heartbeat.cfm");

            final var dapClient = new DapUtils.MockClient();

            final var socket = new Socket();
            socket.connect(new InetSocketAddress("localhost", portBindings.dap));
            final var launcher = DSPLauncher.createClientLauncher(dapClient, socket.getInputStream(), socket.getOutputStream());
            launcher.startListening();
            final var dapServer = launcher.getRemoteProxy();

            DapUtils.init(dapServer).join();
            DapUtils.attach(dapServer).join();

            DapUtils
                .setBreakpoints(dapServer, "/var/www/a.cfm", 2)
                .join();

            final var url = "http://localhost:" + portBindings.http + "/a.cfm";

            // 1) stop in the frame and only fetch the stack; the session must not be touched
            {
                final var response = new CompletableFuture<List<String>>();
                final var threadID = DapUtils
                    .doWithStoppedEventFuture(dapClient, () -> getAsync(url, response))
                    .get(5000, TimeUnit.MILLISECONDS)
                    .getThreadId();

                DapUtils.getStackTrace(dapServer, threadID).join();
                DapUtils.continue_(dapServer, threadID);

                assertEquals(List.of(), sessionCookies(response.get(5000, TimeUnit.MILLISECONDS)),
                    "stopping in a frame must not start a session");
            }

            // 2) stop again and ask for the scopes; the session scope is listed, and now it is initialised
            {
                final var response = new CompletableFuture<List<String>>();
                final var threadID = DapUtils
                    .doWithStoppedEventFuture(dapClient, () -> getAsync(url, response))
                    .get(5000, TimeUnit.MILLISECONDS)
                    .getThreadId();

                final var stackTrace = DapUtils.getStackTrace(dapServer, threadID).join();
                final var scopes = DapUtils
                    .getScopes(dapServer, stackTrace.getStackFrames()[0].getId())
                    .join()
                    .getScopes();

                assertTrue(
                    Arrays.stream(scopes).anyMatch(s -> s.getName().equals("session")),
                    "session scope is still listed when requested"
                );

                DapUtils.continue_(dapServer, threadID);

                assertFalse(
                    sessionCookies(response.get(5000, TimeUnit.MILLISECONDS)).isEmpty(),
                    "requesting the scopes starts the session"
                );
            }

            DapUtils.disconnect(dapServer);
        }
        finally {
            dockerClient.stopContainerCmd(containerID).exec();
            dockerClient.removeContainerCmd(containerID).exec();
        }
    }

    // Initialising the session makes Lucee queue cfid/cftoken Set-Cookie headers (the app has setclientcookies=true).
    // Don't use onSessionStart as the signal: when it's defined, Lucee starts the session eagerly on every request.
    private static List<String> sessionCookies(List<String> setCookieHeaders) {
        return setCookieHeaders
            .stream()
            .filter(h -> h.toLowerCase().startsWith("cfid=") || h.toLowerCase().startsWith("cftoken="))
            .collect(Collectors.toList());
    }

    private static void getAsync(String url, CompletableFuture<List<String>> out) {
        new java.lang.Thread(() -> {
            try {
                final HttpResponse r = new NetHttpTransport().createRequestFactory().buildGetRequest(new GenericUrl(url)).execute();
                try {
                    final var cookies = r.getHeaders().getHeaderStringValues("set-cookie");
                    out.complete(cookies == null ? List.<String>of() : cookies);
                }
                finally {
                    r.disconnect();
                }
            }
            catch (IOException e) {
                out.completeExceptionally(e);
            }
        }).start();
    }
}
