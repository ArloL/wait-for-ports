package io.github.arlol.waitforports;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public class WaitForPorts {

	private static final int TIMEOUT_MS = 10_000;
	private static final String SUCCESS = "Success";
	private static final Path CONFIG_FILE = Path.of(".wait-for-ports");
	private static final String DEFAULT_URI = "http://localhost:8080";
	private static final String TIMEOUT_OPTION = "--timeout";
	private static final String USAGE = "Usage: wait-for-ports [--timeout SECONDS] [ENDPOINT...]";

	public static void main(String[] args) {
		if (args.length == 1 && "--version".equals(args[0])) {
			System.out.println(getVersion());
			System.exit(0);
		}
		try {
			int exitCode = run(args, CONFIG_FILE);
			if (exitCode != 0) {
				System.exit(exitCode);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			System.err.println("Interrupted while waiting for ports");
		}
	}

	static int run(String[] args, Path configFile) throws InterruptedException {
		String[] endpointArgs = args;
		// Without the option: far enough away to never be reached.
		long timeout = Long.MAX_VALUE / 2;
		if (args.length > 0 && TIMEOUT_OPTION.equals(args[0])) {
			int seconds = args.length > 1 ? parseSeconds(args[1]) : 0;
			if (seconds <= 0) {
				System.err.println(USAGE);
				return 2;
			}
			timeout = TimeUnit.SECONDS.toNanos(seconds);
			endpointArgs = Arrays.copyOfRange(args, 2, args.length);
		}
		long deadline = System.nanoTime() + timeout;
		Collection<URI> endpoints = endpoints(endpointArgs, configFile);
		waitForEndpoints(endpoints, deadline);
		if (!endpoints.isEmpty()) {
			System.err.println(
					"Timed out waiting for: " + endpoints.stream()
							.map(URI::toString)
							.sorted()
							.collect(Collectors.joining(", "))
			);
			return 1;
		}
		return 0;
	}

	private static int parseSeconds(String value) {
		try {
			return Integer.parseInt(value);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	static Collection<URI> endpoints(String[] args, Path configFile) {
		return uris(args, configFile).stream()
				.map(URI::create)
				.collect(Collectors.toSet());
	}

	static Collection<String> uris(String[] args, Path configFile) {
		if (args.length > 0) {
			return Arrays.asList(args);
		}
		if (Files.isReadable(configFile)) {
			try {
				return Files.readAllLines(configFile);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
		return List.of(DEFAULT_URI);
	}

	// Probes every endpoint once per round until none are left, starting a
	// round every TIMEOUT_MS milliseconds, or until the deadline, which is a
	// System.nanoTime().
	private static void waitForEndpoints(
			Collection<URI> endpoints,
			long deadline
	) throws InterruptedException {
		while (!endpoints.isEmpty() && !isOver(deadline)) {
			long nextRound = System.nanoTime()
					+ TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
			probe(endpoints, deadline);
			if (!endpoints.isEmpty()) {
				long now = System.nanoTime();
				TimeUnit.NANOSECONDS
						.sleep(Math.min(nextRound - now, deadline - now));
			}
		}
	}

	private static boolean isOver(long deadline) {
		return deadline - System.nanoTime() <= 0;
	}

	// How long a single step may block. At least 1, as 0 means forever.
	private static int blockingMillis(long deadline) {
		long remaining = TimeUnit.NANOSECONDS
				.toMillis(deadline - System.nanoTime());
		return (int) Math.max(1, Math.min(TIMEOUT_MS, remaining));
	}

	static void probe(Collection<URI> endpoints, long deadline)
			throws InterruptedException {
		Iterator<URI> iterator = endpoints.iterator();
		while (iterator.hasNext() && !isOver(deadline)) {
			URI uri = iterator.next();
			System.out.print("Testing " + uri + " : ");
			try {
				if (isReady(uri, deadline)) {
					iterator.remove();
				}
			} catch (IOException e) {
				System.out.println(e.getMessage());
			}
		}
	}

	// True when the endpoint can be dropped: it answered as expected, or its
	// scheme is not supported.
	static boolean isReady(URI uri, long deadline)
			throws IOException, InterruptedException {
		String scheme = uri.getScheme();
		if ("tcp".equals(scheme) || "telnet".equals(scheme)) {
			return isTcpReady(uri, deadline);
		}
		if ("http".equals(scheme) || "https".equals(scheme)) {
			return isHttpReady(uri, deadline);
		}
		System.out.println(scheme + " not supported");
		return true;
	}

	static boolean isTcpReady(URI uri, long deadline) throws IOException {
		try (Socket socket = new Socket()) {
			socket.connect(
					new InetSocketAddress(uri.getHost(), uri.getPort()),
					blockingMillis(deadline)
			);
			socket.setSoTimeout(blockingMillis(deadline));
			if (isClosedByServer(socket)) {
				System.out.println("Disconnected");
				return false;
			}
		}
		System.out.println(SUCCESS);
		return true;
	}

	private static boolean isClosedByServer(Socket socket) throws IOException {
		try {
			return socket.getInputStream().read() == -1;
		} catch (SocketTimeoutException e) {
			// A server that accepts but stays silent is up.
			return false;
		}
	}

	static boolean isHttpReady(URI uri, long deadline)
			throws IOException, InterruptedException {
		// HTTP 1.1 since the fallback to 1.1 times out with yarn server
		// ¯\_(ツ)_/¯
		HttpRequest request = HttpRequest.newBuilder()
				.version(HttpClient.Version.HTTP_1_1)
				.uri(uri)
				.timeout(Duration.ofMillis(blockingMillis(deadline)))
				.build();
		int actual = HttpClient.newBuilder()
				.build()
				.send(request, HttpResponse.BodyHandlers.discarding())
				.statusCode();
		if (actual != expectedStatusCode(uri)) {
			System.out.println("Status code is " + actual);
			return false;
		}
		System.out.println(SUCCESS);
		return true;
	}

	static int expectedStatusCode(URI uri) {
		String fragment = uri.getFragment();
		if (fragment != null && !fragment.isBlank()) {
			return Integer.parseInt(fragment);
		}
		return 200;
	}

	public static String getVersion() {
		try {
			Enumeration<URL> resources = WaitForPorts.class.getClassLoader()
					.getResources("META-INF/MANIFEST.MF");
			while (resources.hasMoreElements()) {
				URL url = resources.nextElement();
				Manifest manifest = new Manifest(url.openStream());
				if (isApplicableManifest(manifest)) {
					Attributes attr = manifest.getMainAttributes();
					return get(attr, "Implementation-Title") + " version \""
							+ get(attr, "Implementation-Version") + "\"";
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return "";
	}

	private static boolean isApplicableManifest(Manifest manifest) {
		Attributes attributes = manifest.getMainAttributes();
		return "wait-for-ports".equals(get(attributes, "Implementation-Title"));
	}

	private static Object get(Attributes attributes, String key) {
		return attributes.get(new Attributes.Name(key));
	}

}
