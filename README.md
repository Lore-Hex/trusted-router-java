# TrustedRouter Java SDK

[![CI](https://github.com/Lore-Hex/trusted-router-java/actions/workflows/ci.yml/badge.svg)](https://github.com/Lore-Hex/trusted-router-java/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

The official Java SDK for [TrustedRouter](https://trustedrouter.com). It works from Java,
Kotlin, Android, and any JVM application.

The SDK provides:

- OpenAI compatible chat completions and streaming
- OpenAI Responses API and typed Responses SSE events
- Anthropic Messages and embeddings
- Synth, Advisor, Selector, MapReduce, and Subagent orchestration tools
- End-to-end encrypted batches, sealed Pool orders, and plain batches
- Explicit ZDR, confidential/E2E, US, EU-alias, provider-order, price, latency, and throughput routing
- Typed errors that distinguish router failures from provider failures
- Billing, credits, activity, models, providers, and Broadcast destinations
- OAuth credit delegation with PKCE and Android deep link validation
- Google Confidential Space attestation verification
- Java 17 bytecode, `java.security` Ed25519 receipt verification, and a `CompletableFuture` async
  facade

Inference uses `https://api.trustedrouter.com/v1`. Control operations use
`https://trustedrouter.com/v1`. The SDK keeps those planes separate so prompt traffic never
silently falls back to the control plane.

## Install

The SDK is in our own Maven repository, `https://maven.trustedrouter.com`. It is not on Maven Central,
so add the repository to your build as well as the dependency.

Gradle:

```kotlin
repositories {
    mavenCentral()
    maven("https://maven.trustedrouter.com") {
        content { includeGroup("com.trustedrouter") }
    }
}

dependencies {
    implementation("com.trustedrouter:trusted-router:0.5.1")
}
```

An Android project lists its repositories in `settings.gradle.kts` instead. Add the entry there, and only
the dependency to your module's `build.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.trustedrouter.com") {
            content { includeGroup("com.trustedrouter") }
        }
    }
}
```

Maven:

```xml
<repository>
  <id>trustedrouter</id>
  <url>https://maven.trustedrouter.com</url>
</repository>
```

```xml
<dependency>
  <groupId>com.trustedrouter</groupId>
  <artifactId>trusted-router</artifactId>
  <version>0.5.1</version>
</dependency>
```

```xml
<dependency>
  <groupId>com.squareup.okhttp3</groupId>
  <artifactId>okhttp-jvm</artifactId>
  <version>5.3.0</version>
</dependency>
```

The first goes in `<repositories>` of your `pom.xml`, the other two in `<dependencies>`. Gradle finds
OkHttp's JVM classes by itself; Maven does not, and without the last entry it fails with
`NoClassDefFoundError: okhttp3/...` when your program starts.

A published version never changes. To check that this repository's release workflow made a jar, download
it and use the GitHub CLI:

```sh
curl -fO https://maven.trustedrouter.com/com/trustedrouter/trusted-router/0.5.1/trusted-router-0.5.1.jar
gh attestation verify trusted-router-0.5.1.jar --repo Lore-Hex/trusted-router-java \
  --signer-workflow Lore-Hex/trusted-router-java/.github/workflows/release.yml
```

To build and install it from source instead (JDK 17 and `python3`), run
`./gradlew publishToMavenLocal -PlocalPublication` in a checkout of the version's tag, and add
`mavenLocal()` to your repositories.

Generate the API reference locally with `./gradlew javadoc -PlocalPublication`.
The publication includes source and Javadoc JARs for IDE navigation and hover documentation.
The JPMS automatic module name is `com.trustedrouter.sdk`.

The JVM artifact requires JDK 17. Ed25519 entered the standard JDK provider in JDK 15; the project
uses its existing JDK 17 build toolchain as the published runtime floor instead of adding a second
cryptography provider. Android consumers need a platform/toolchain that supplies the same
`java.security` Ed25519 algorithms. The artifact includes consumer R8/ProGuard rules that preserve
its Gson wire models in minified release builds.

## Java quickstart

Set `TRUSTEDROUTER_API_KEY` in the environment. Do not put a production API key in source code.

```java
import com.trustedrouter.TrustedRouterClient;
import com.trustedrouter.models.ChatCompletion;
import com.trustedrouter.requests.ChatRequest;

TrustedRouterClient client = new TrustedRouterClient(
        System.getenv("TRUSTEDROUTER_API_KEY"));

ChatCompletion completion = client.chatCompletions(ChatRequest.builder()
        .model("trustedrouter/auto")
        .message("user", "Reply with PONG")
        .maxTokens(64)
        .build());

System.out.println(completion.firstText());
System.out.println(completion.getUsage().getCostMicrodollars());
```

The complete compiling example is in [`examples/java/Quickstart.java`](examples/java/Quickstart.java).

## Kotlin

The SDK has a normal Java API, so Kotlin needs no wrapper. This coroutine example
also uses `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2` in the application:

```kotlin
import com.trustedrouter.TrustedRouterClient
import com.trustedrouter.requests.ChatRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val client = TrustedRouterClient(System.getenv("TRUSTEDROUTER_API_KEY"))

val completion = withContext(Dispatchers.IO) {
    client.chatCompletions(
        ChatRequest.builder()
            .model("trustedrouter/fast")
            .message("user", "Reply with PONG")
            .maxTokens(64)
            .build()
    )
}

println(completion.firstText())
```

Alternatively, use `client.async().chatCompletions(request)` to receive a
`CompletableFuture<ChatCompletion>`.

## Android keys and OAuth

Never embed a reusable server API key in an APK. It can be extracted. For a user-facing app,
use TrustedRouter OAuth credit delegation so each user authorizes a limited key.

```java
OAuthAuthorizeOptions options = OAuthAuthorizeOptions
        .builder("myapp://oauth/trustedrouter")
        .keyLabel("My Android app")
        .limit("5.00")
        .usageLimitType("monthly")
        .build();

TrustedRouterClient publicClient = new TrustedRouterClient(
        TrustedRouterOptions.builder().build());
OAuthAuthorization authorization = publicClient.createOAuthAuthorization(options);

// Open authorization.getUrl() in a Custom Tab and retain authorization securely.
```

When Android returns to the app, convert the Intent data to a `java.net.URI`
named `callbackUri`:

```java
OAuthCallback callback = OAuth.parseCallback(
        callbackUri.toString(), authorization.getState());

OAuthToken token = publicClient.exchangeOAuthKey(
        callback.getCode(),
        authorization.getCodeVerifier(),
        authorization.getCodeChallengeMethod());

TrustedRouterClient userClient = new TrustedRouterClient(token.getKey());
```

`OAuth.parseCallback` rejects state mismatch, denial, malformed callbacks, and missing codes.
Store the delegated key with Android Keystore backed storage. Do not log it.

## Streaming

Streams are blocking and closeable. Read them on a worker thread and always use
try-with-resources.

```java
ChatRequest request = ChatRequest.builder()
        .model("z-ai/glm-5.2")
        .message("user", "Explain TLS exporters in three paragraphs")
        .build();

try (TextStream stream = client.chatCompletionsText(request)) {
    for (String text = stream.read(); text != null; text = stream.read()) {
        System.out.print(text);
    }
}
```

For content, thinking, tools, and usage, consume typed chunks:

```java
try (EventStream<ChatCompletionChunk> stream = client.chatCompletionsChunks(request)) {
    for (ChatCompletionChunk chunk = stream.read(); chunk != null; chunk = stream.read()) {
        for (ChatCompletionChunk.Choice choice : chunk.getChoices()) {
            String thinking = choice.getDelta().getReasoning();
            String content = choice.getDelta().getContent();
            if (thinking != null) System.out.print(thinking);
            if (content != null) System.out.print(content);
        }
        if (chunk.getUsage() != null) {
            System.out.println("cost microdollars="
                    + chunk.getUsage().getCostMicrodollars());
        }
    }
}
```

The parser requires the final `[DONE]` marker. A truncated or empty SSE connection raises an
`InternalException` instead of looking like a successful empty answer. Each SSE line and complete
frame is capped at 1 MiB before a Java `String` is allocated.

## Responses API

```java
ResponseObject response = client.responses(ResponsesRequest.builder()
        .model("moonshotai/kimi-k3")
        .instructions("Be concise")
        .input("Give me three names for a database migration tool")
        .parameter("store", false)
        .parameter("max_output_tokens", 300)
        .build());
```

Streaming:

```java
ResponsesRequest request = ResponsesRequest.builder()
        .model("moonshotai/kimi-k3")
        .input("Give me three names for a database migration tool")
        .build();
try (EventStream<ResponseEvent> events = client.responsesEvents(request)) {
    for (ResponseEvent event = events.read(); event != null; event = events.read()) {
        if ("response.output_text.delta".equals(event.getEvent())) {
            System.out.print(event.getData().get("delta").getAsString());
        }
    }
}
```

Use `responsesInputTokens(request)` for stateless input token counting.

## Images

Use the normal OpenAI content-part shape. Public HTTPS URLs and base64 data URLs are accepted by
the TrustedRouter gateway and normalized inside the attested prompt path.

```java
JsonArray content = new JsonArray();
JsonObject text = new JsonObject();
text.addProperty("type", "text");
text.addProperty("text", "What is in this image?");
content.add(text);

JsonObject image = new JsonObject();
image.addProperty("type", "image_url");
JsonObject imageUrl = new JsonObject();
imageUrl.addProperty("url", "https://example.com/photo.jpg");
image.add("image_url", imageUrl);
content.add(image);

JsonObject message = new JsonObject();
message.addProperty("role", "user");
message.add("content", content);

ChatCompletion result = client.chatCompletions(ChatRequest.builder()
        .model("google/gemini-3.1-flash-image-preview")
        .message(message)
        .build());
```

The SDK does not impose an artificial request-size limit and has a regression test for a 1.25 MB
multimodal payload. The gateway and selected model still enforce their documented limits.

## Function tools

Tool definitions pass through with the OpenAI shape. Your application executes its own tools.

```java
JsonObject function = new JsonObject();
function.addProperty("name", "get_weather");
function.addProperty("description", "Get weather for a city");
JsonObject parameters = new JsonObject();
parameters.addProperty("type", "object");
JsonObject properties = new JsonObject();
JsonObject city = new JsonObject();
city.addProperty("type", "string");
properties.add("city", city);
parameters.add("properties", properties);
function.add("parameters", parameters);

JsonObject tool = new JsonObject();
tool.addProperty("type", "function");
tool.add("function", function);

ChatCompletion result = client.chatCompletions(ChatRequest.builder()
        .model("moonshotai/kimi-k3")
        .message("user", "What is the weather in Miami?")
        .tool(tool)
        .build());
```

Read `result.getChoices().get(0).getMessage().getToolCalls()` and send the tool result in the next
request.

## Synth

`FusionRequest` is the typed Java representation of TrustedRouter Synth. The older Fusion name is
retained for API compatibility.

```java
FusionRequest request = FusionRequest.builder()
        .message("user", "Review this migration plan for correctness")
        .analysisModels(Arrays.asList(
                "minimax/minimax-m3",
                "~kimi/latest",
                "~zai/glm-latest"))
        .judgeModel("minimax/minimax-m3")
        .fallbackJudges(Arrays.asList("~kimi/latest"))
        .fallbackFinalModels(Arrays.asList("~zai/glm-latest"))
        .selectionStrategy(TrustedRouter.SELECTION_SYNTHESIZE_NON_REFUSALS)
        .panelPrompt("Identify concrete defects")
        .synthesisPrompt("Return one actionable answer")
        .build();

ChatCompletion answer = client.synth(request);
```

Synth may take an hour unless the call supplies an explicit timeout. See [Timeouts](#timeouts).

The atomic orchestration tool helpers are also available:

```java
ChatRequest.builder().advisor(advisorParameters);
ChatRequest.builder().fusion(synthParameters);
TrustedRouter.orchestrationTool("trustedrouter:selector", selectorParameters);
TrustedRouter.orchestrationTool("trustedrouter:mapreduce", mapReduceParameters);
```

## Encrypted batches

`client.batches()` sends many requests as one job, for the gateway's four batch endpoints:
`/v1/chat/completions`, `/v1/responses`, `/v1/messages` and `/v1/embeddings`. The first three also
take [sealed Pool orders](#sealed-pool-orders). A batch is **sealed** unless you ask for an unsealed
one. `client.async().batches()` has the same calls with futures. The types are in
`com.trustedrouter.batches`.

Sealed batches are end-to-end encrypted. The library encrypts each request on your machine. The
gateway's attested enclave sends it, encrypted, to a confidential provider, and each answer comes
back encrypted to a key that only you hold.

While the gateway does not take sealed batches from your account, the first attempt of a new `create`
ends with `SealedBatchesNotTakenException`. After an attempt that had no answer, and for a stored body
that is sent again, the same answer settles nothing, and the exception is
`SealedCreateUncertainException` (below).

Every batch says how it is protected, in its `sealed` field:

- `sealed: true`: each request is encrypted on your machine to the gateway's sealing key. The checks
  below establish that when the key's attestation token was minted, an enclave running an image on the
  signed custody list held the key's private half. Each answer comes back signed by the key's epoch
  and encrypted to a result key: one that the library makes on your machine, or one that you pass in
  as `resultKey` and keep elsewhere. Its public half goes to the gateway in the batch's header; its
  private half is never sent.
- `sealed: false`: an unsealed batch, encrypted at rest using the cloud key service. Its answers are
  not sealed to you.
- `provider_native: true`: an unsealed batch that was uploaded to a model provider as a file to get
  the provider's batch price. Never set on a sealed batch.

**Who holds the sealing key.** Its private half exists only inside attested gateway enclaves, and one
enclave hands it only to another whose image is on the custody list. So nobody, the operator included,
can read a sealed batch without first publishing a gateway release that does it. If every enclave that
holds the key stops and no hand-off to another can complete, the key is lost, and a batch that has not
finished cannot be (the outcome `KEY_LOST`, below).

**By default, each sealed request goes to a confidential provider.** It runs the model on verified
hardware and keeps nothing. The [model list](https://trustedrouter.com/models?filter=confidential)
shows which models have one. If none of them can run a request's model, that request's answer is an
error, and nothing is charged for it. For now, Privatemode gets no sealed request, and NEAR AI gets
none for GLM 5.3 Flash.

To allow other providers, set `provider.min_privacy` in the request's body:
`"provider": {"min_privacy": "zdr"}` allows any that keeps nothing, and `"open"` in its place allows
any at all. If a request goes to a provider that is not confidential, that provider sees the request
and its answer, and TrustedRouter may be able to see them through its account with that provider. An
embeddings request may set no other provider preference, and a sealed Pool order takes none.

**What stays visible.** The gateway's operator sees what prices and routes the requests, as with any
other call: a hash or tag that identifies the API key that owns the batch, the endpoint, the number of
requests and their sizes, the timing, and for each request its model and fallback models, its service
tier, the names of the parameters that it uses, its kinds of input (text or images, say), its routing
wishes, the provider that was chosen, and the estimated and counted tokens.

Sealed batches use the cryptography of the Java platform. JDK 17 has all of it. On a platform that
lacks a part, as an Android version without X25519 or Ed25519 does, every call for sealed batches ends
with `SealedCryptoUnavailableException` before anything is read or sent.

**A new sealed batch cannot be made on Android for now**, on any version: the library fetches the
evidence for the sealing key with the certificate authorities that come with the Java runtime and with
no others, and Android has no such file. There `create` ends with `SealingKeyException`
(`trust_client_unavailable`) before it seals anything. Opening a job file, following its job and reading
its answers work on Android where the platform has the algorithms.

**Making a new sealed batch needs one more library**, which checks the Sigstore signature of the
custody list. This SDK does not bring it along, so add it to your application's dependencies:

```text
dev.sigstore:sigstore-java:2.4.0
```

```java
JsonObject body = JsonParser.parseString("""
        {"messages": [{"role": "user", "content": "hi"}]}
        """).getAsJsonObject();
SealedBatchJob job = client.batches().create(NewSealedBatch.builder()
        .endpoint("/v1/chat/completions")
        .model("meta-llama/llama-3.3-70b-instruct")
        .requests(List.of(BatchRequest.of("a", body)))
        .jobFile(Path.of("orders-2026-12.sealed.json"))   // the job is kept here
        .build());
job.await(Duration.ofHours(26));                 // up to 25 hours for the job, and time to poll
for (SealedBatchResult result : job.results()) { // verified and opened, in request order
    System.out.println(result.getCustomId() + " " + result.getResponse() + " " + result.getError());
}

// Later, in another process:
SealedBatchJob again = client.batches().open(Path.of("orders-2026-12.sealed.json"));
```

**The job file is the job.** `create` writes it, and the sealed body beside it
(`orders-2026-12.sealed.body`), before it sends the batch. For a result key that the library made, it
holds the key's private seed in the clear: whoever has the file can read the answers, and without it
nobody can. Keep it where your secrets live; the library never prints the seed and never puts it in an
exception. For a key that you pass in as `resultKey`, the job file keeps only its name and public
half. The job file also lists your custom ids in plain text, unless you build the batch with
`keepCustomIds(false)`. On Linux and macOS the library makes both files readable by you only (mode
0600). Windows and some file systems do not keep that mode: there the files take the access rules of
their folder, so keep them in a folder only you can read. The Python, JavaScript and Go clients use
the same file, so a job with an X25519 result key, as every job made here has, can be handed from one
client to another.

Once the job file says that the batch was accepted, `create` removes the sealed body if it can. An
interrupted write or a failed cleanup can leave temporary files in the job's folder, even if the job
file never got its name, and also after a `create` that went well. When you clear the seed, look for
every file like `.orders-2026-12.sealed.json.<hex>.tmp`: each can hold all that the job file holds, the
seed too.

Let one program at a time work on a job file. Nothing locks it, so of two programs that change it at
the same moment one can undo what the other saved. Threads of one program take turns at it.

Before it sends the batch, `create` syncs the folder of the files to its disk. If that fails, the call
does not send the batch (`folder_not_synced`). The anonymous requests for the sealing key and its
evidence can have gone out by then. Once the batch has been sent, a failed sync of the folder ends
nothing: a crash could then bring back the earlier file, which says less and nothing that is wrong.
Where the system has no such sync, as on Windows, `create` goes on. When the job file itself cannot be
written after the batch was sent, the call ends with the file system's error and the file says what it
said before: the batch may exist, so keep both files and `refresh()` the job once the disk takes writes
again.

A file system without hard links can be left with an empty file at one of the two names, when a
process ends while its `create` puts the files in place. A call that is given the name of an empty job
file says so (`job_file_empty`), whether or not there is a body beside it. A job that was open before
says `job_file_invalid`. An empty body alone is noticed by a new `create`: to the other calls there is
no job file (`job_file_missing`). What an empty file means only you can know. If a new batch was being
made at that name when its process ended, and nothing else has touched the file, nothing of that batch
was sent, and both names can go. If the file may ever have held a job (a copy that broke off, a disk
that was full, a name used before), keep both files and look for a copy first.

What each call checks before it returns anything:

- `create` returns the job when something that the key's epoch signed for the batch has verified (its
  receipt, as a rule), or when the job file says already that the batch was accepted.
- `refresh()` of a running job checks the receipt in the answer, and `isReceiptVerified()` says whether
  it verified. `getStatus()` and `getRequestCounts()` are as the gateway says them: they are not
  signed, and nothing checks them. Once the job has ended, the signed final summary alone is checked,
  and the status is the summary's. Use the summary's `getCount()`, `getCompleted()` and `getFailed()`
  for verified counts.
- `await(timeout)` repeats `refresh()` and returns when a final summary has verified. Like `refresh()`
  it does not say whether the set of answers is complete.
- `results()` gives nothing until the summary and the whole set of answers have passed their checks;
  each answer is opened as it is given. At an answer that does not open, `read()` throws an
  `IOException`, and a `for` loop an `UncheckedIOException` with that as its cause. An unchecked
  exception of a key of your own goes on as it is in both. The first failure ends these results: ask the
  job for its `results()` again to try once more.
- `verify(bytes)` makes those checks, without the network, on the answer to a read that you saved as it
  came.

Some outcomes of an attempt settle nothing: no answer, a `429`, a `5xx`, a `200` or `202` without a
receipt that verifies, and some `409` answers (one with a body over 4,096 bytes, one without an error
code that the library can read, one with the code `sealing_key_unknown`, and one with the code
`sealing_key_expired` in which no refusal verifies). After these the create is sent again, the same
bytes, if another attempt fits in its `timeout`: 300 seconds for a create and 60 for a read unless you
say otherwise. Any other answer ends the create. After a refusal that verifies, the library first looks
for the batch by its ID, since an earlier attempt may have got through. The timeout holds back no first
attempt, and it cuts none short.

The library never seals the same requests a second time by itself. If the outcome stays unknown,
`SealedCreateUncertainException` says that **the batch may exist**, and the library removes neither
file.

Interrupting the thread ends a call that is using the network, with an `InternalException` whose status
is 499. Cancelling a future gives whoever waits for it a `CancellationException`, also when its call had
not begun. After either, nothing more is sent for that call. Code of yours that it is waiting for (what
makes the requests, or a key kept elsewhere) runs until it returns, and an update of the Sigstore root
that is under way goes on, since all calls share it. If a create had been sent by then, the batch may
exist too, and the library leaves its job file.

When a batch may exist,

- `create(jobFile)` alone returns the job at once if it is known to be accepted. Otherwise it sends the
  stored body again or, if that is gone, looks for the batch by its ID,
- `refresh()` of the opened job looks for the batch, or
- a new batch with `replaces(oldJobFile)` seals the requests again, knowing that a second batch may
  then run and be charged beside the first.

Every attempt of a create goes with the client's API key, which the batch belongs to. The library
sends each request once and decides for itself about the next one. If your `OkHttpClient` has
interceptors, let them do the same: the library cannot see what an interceptor sends again.

Most of what goes wrong with a sealed batch has an exception of a family of its own,
`SealedBatchException`, whose `getReason()` is stable: `SealingKeyException` (nothing was sealed),
`SealedCreateException` and its kinds, `SealedBatchReadException` and `SealedCheckException`. A file that
cannot be written is the file system's own `IOException`. An answer of the gateway that nothing signs is
named by its code and never quoted. When the gateway finds a request not valid, and its signed detail
verifies and opens, the exception is a `SealedRequestRejectedException`. Its message can quote from your
request: log its `getReason()` alone.

**Save finished results before the deadline.** A finished batch is served for 28 days from
`getEndedAt()` in the signed summary, and a Pool order for 25. After that a read ends with
`SealedBatchReadException` whose outcome is `EXPIRED`, and once storage has removed the batch,
`NOT_FOUND`. If it is `KEY_LOST`, keep the job file private and contact support with the batch ID to
ask for a refund.

Before it seals, a new `create` checks the sealing key, in six steps:

1. The answer to `GET /sealing-key`. The library asks for it uncompressed, takes at most 1 MiB, and
   refuses an answer that comes compressed all the same.
2. Its attestation token: Google's signature, the issuer, the audience, its times, and the claims of a
   production Confidential Space.
3. The token's binding of the exact bytes of the key document.
4. A custody list from `trust.trustedrouter.com` or its mirror `trust.quill.lorehex.co`. At least one
   host's list must verify against that same host's Sigstore bundle, and the newest one that does and
   is within its times is used. After a newer list an older one is refused. That history belongs to the
   process, or to the class loader that loaded this library: a new process starts with its own.
5. The image that the token names is on that list.
6. The epoch's seal window, with a minute to spare.

Right before the encapsulation the clock is read again and every rule that time can change is applied
once more, and again right after it. If that decision fails, the key is fetched and checked once more,
except when two lists of one time differ: another look may show only one of them. Unless every check
passes, `create` throws `SealingKeyException` with its `getStep()` and `getReason()`: neither file gets
its name, and no batch is sent. An empty temporary file can stay when it cannot be removed. Without the
Sigstore library `create` refuses at step 4
(`sigstore_missing`), before anything is fetched. At step 6 `no_preferred_epoch` means that the gateway
offers no key to seal to just now, so try again later. Google's key set and the lists are fetched on
connections of their own, which use no proxy and trust only the certificate authorities that came with
the Java runtime (its `lib/security/cacerts`), whatever the process or your `OkHttpClient` is set to.
The Sigstore library updates the Sigstore root from `tuf-repo-cdn.sigstore.dev`, at the first check and
then at the first one after 12 hours. When a later update fails, the root in use stays, and the first
check after 10 minutes tries again. The library brings no finished root along, so until a first update has
succeeded each check tries one and, without it, refuses (`sigstore_root_unavailable`).

Encrypted batches have these limits in this client:

- **128 MiB of heap** at least (`-Xmx`). With less, a call can end in an `OutOfMemoryError`.
- **X25519 only.** The answers and requests have no protection against a later quantum computer. The
  Python and Go clients can also use the X-Wing suite. A job file of theirs that holds the private seed
  of an X-Wing result key cannot be opened here at all, not even for the job's state
  (`SealedCryptoUnavailableException`): read such a job with the client that made it. Where that key is
  kept elsewhere, the job can be followed and verified here, but its answers cannot be opened.
- **No orchestration models**, such as Synth or an advisor (`sealed_model_unavailable`). A request
  whose body asks for one, or for web search, fails and is not charged. In a Pool order, `create`
  refuses the batch.
- **Complete results only**, and no deletion by the owner. A read brings the whole set of answers,
  which is held in memory while it is checked. It may be as large as an eighth of the heap that the
  process may use, and 2 GiB at most, and may have 1,000,000 values in 1,000 nested levels that take a
  quarter of the heap at most. One over a limit ends with the reason `too_large`, and a create that
  needs such a read to learn its outcome ends as uncertain, with the same reason. A larger heap
  (`-Xmx`) raises the size, up to 2 GiB with 16 GiB of heap, and what the values may take, but neither
  their number nor their levels. Where you expect large answers, make smaller batches: 1 GiB of heap is
  enough for 50,000 answers of 1 KB each to an X25519 result key (an X-Wing key adds 1.4 KB to each).
  Checking the signatures of that many can take a minute or more. The limits leave room for the
  library's own work on one read: what your program holds at that time, such as many results at once or
  the answers to other reads, comes on top.
- **50,000 requests and 10 MiB** in one batch at most. The 10 MiB are the sealed body's, which is about
  7.5 MiB of requests.
- **A job file** may take a sixteenth of the heap with its content. Nearly all of that is your custom
  ids: 50,000 of 36 ASCII characters each, such as UUIDs, need about 110 MiB of heap. An id with a
  character outside ASCII, or with one that JSON escapes, counts eight times its length: with one accented
  letter in each id it is about 300 MiB. A job file that does not keep the ids (`keepCustomIds(false)`)
  stays far below. A new batch whose job file would take more is not written and not sent (`too_large`).
  For a job file that you open, that reason says nothing about the file, neither that it is right nor that
  it is wrong: keep it, and open it in a process with more heap (`-Xmx`). In every process a job file may
  be 64 MiB long. As long as the batch has no receipt, 8 KiB of that have to be left for what becomes of
  it. A longer file is `job_file_invalid`.
- **1,000 nested levels of JSON** are written and read: `create` refuses a request that goes deeper
  before it sends anything, and an answer that does, or that is no JSON at all, is in `getPlaintext()`
  alone (`getCustomId()`, `getResponse()` and `getError()` are null). So is an answer that would take
  more than a quarter of the heap with its values. A response or an error that is not an object is
  there alone as well.
- There is no command-line program for batches.

Unsealed batches use the plain batch API, and need none of this:

```java
JsonObject body = JsonParser.parseString("""
        {"messages": [{"role": "user", "content": "hi"}]}
        """).getAsJsonObject();
JsonObject batch = client.batches().createUnsealed(UnsealedBatch.builder()
        .endpoint("/v1/chat/completions")
        .model("meta-llama/llama-3.3-70b-instruct")
        .requests(List.of(BatchRequest.of("a", body)))
        .build());
System.out.println(client.batches().retrieveUnsealed(batch.get("id").getAsString()));
```

An unsealed create is sent once. When it ends without an answer that the library can read, the batch
may have been made all the same, and creating it again can be charged a second time.

### Sealed Pool orders

With a `pool`, a sealed batch is an end-to-end encrypted order in TrustedRouter's Pool: it waits for
capacity at your price, and runs on confidential providers only. The
[Pool page](https://trustedrouter.com/docs/pool#sealed-pool) has all the terms, and says what a Pool
batch may contain. For a request that it may not contain, `create` refuses the whole batch. If the
signed detail can be opened, that is a `SealedRequestRejectedException` with the request's
`getIndex()`. A result key that you keep elsewhere has to be passed again for that when a stored body is
sent (`StoredSealedBatch`).

```java
JsonObject body = JsonParser.parseString("""
        {"messages": [{"role": "user", "content": "hi"}], "max_tokens": 512}
        """).getAsJsonObject();
SealedBatchJob job = client.batches().create(NewSealedBatch.builder()
        .endpoint("/v1/chat/completions")  // or /v1/responses, or /v1/messages
        .model("professional")             // the grade: advanced, professional or efficient
        .pool(BatchPool.builder().maxPrice("85%").finishWithin("4h").onDeadline("cancel").build())
        .requests(List.of(BatchRequest.of("a", body)))
        .jobFile(Path.of("summary.sealed.json"))
        .build());
// The order runs for at most 4 + 25 hours.
SealedBatchStatus ended = job.await(Duration.ofHours(30));
System.out.println(ended.getStatus() + " " + ended.getSummary().getUsage().getCostMicrodollars());
for (SealedBatchResult result : job.results()) {  // each has a response or an error
    System.out.println(result.getCustomId() + " " + result.getResponse() + " " + result.getError());
}
```

For now the gateway takes these terms. The library sends them as you give them:

- `max_price` (`maxPrice`) is a percentage from `"0.01%"` to `"10000%"`.
- `finish_within` (`finishWithin`) is from 60 seconds to three days (`"90s"` or `"3d"`, say), and not
  `"instant"`. It counts from when the order is placed, which can be up to an hour after the create.
- `on_deadline` (`onDeadline`) has to be given, as `"cancel"`. Left out, it means `"spot"`, which a
  sealed order cannot have. At the deadline the gateway asks for the order to be cancelled, and nothing
  runs at the ordinary price. What was matched before the order closed can still run and be charged.
- `min_privacy` (`minPrivacy`) is `"confidential"`, or left out.

Terms without a valid form (no `max_price`, an unknown term or an empty value, say) end `create` with
`SealedFormatException` before anything is sealed or sent; `createUnsealed` sends its terms as you give
them, for the gateway to judge. A term that the gateway does not take ends `create` with
`SealedCreateException`, whose `getParam()` names it (`pool.on_deadline`, say). The terms are part of
what was sealed: to change one, create a new batch with a new job file.

When the exception's reason is `sealed_pool_unavailable` and its param is `pool`, the gateway instance
that answered takes no sealed Pool orders from your account now. If the job file already has an
acceptance, `create` gives the job instead. If the library knows that the body may have been sent
before, the exception is a `SealedCreateUncertainException`: the earlier sending may have been accepted,
so `refresh()` the job first, once no other call is working on its job file. (When the reason is
`bad_request`, `pool` is about the form of the block.)

The results come at the end, all together. With an active API key, and unless the sealing key or an
answer was lost or the time for reading is over, `await` can give the status whichever way the order
ends, and `results()` a signed answer for every request:

- `completed`: every request has its answer, which can still be an error.
- `expired`: when the job was ended, at least one request had no kept answer. Each of these gets the
  error `batch_item_not_run`. A request that was never matched is not charged. In rare cases a request
  ran and was charged, and its answer was lost: a charge can then be given back (below).
- `failed`: the gateway recorded a refusal, and every request gets the code of that refusal:
  `pool_insufficient_balance` if it was for too little credit, `key_window_limit_exceeded` if it was
  for a daily, weekly or monthly limit of the key, `key_limit_exceeded` if it was for the key's total
  limit, and `pool_key_capped` if Pool could not hold orders against the key's limits at that time.
  `create` checks none of these. The daily, weekly and monthly limits are checked before the total
  one, so you get their code even if the hold (below) is above what is left of both. If the gateway
  first records that the time to place the order is over (one hour from the create, or `finish_within`
  if that is shorter), the job ends as `expired`. None of this costs anything.

An order runs for at most `finish_within` and 25 hours, counted from the create. The summary normally
comes right after the order's end, and later if the gateway was interrupted. When `await` runs out of
time, call it again on the same job.

To try again, seal only the requests that you still need, as a new batch with a new job file. What was
charged already can be charged again.

The worst case at your `max_price` is held from your credits when the order is placed. You are charged
for the tokens that ran, at the price of the round that ran them, and the rest of the hold is released
when the order is final. Disabling the API key does not cancel an order, but `refresh()`, `await` and
`results()` can then fail.

What stays visible to TrustedRouter is as for every sealed batch (above). Besides that, the exchange,
which matches the orders, sees the grade, your `max_price` and `finish_within`, and for each request
the length of its body in bytes and its output cap. It never sees the requests. For now, Privatemode
gets none.

Save the results early. Reading ends 25 days after `getEndedAt()`, and that time can lie before you
could first read them.

Within a year after the create, the workspace's owner can ask support to give a charge back as credit,
which comes once the order is final. If a request that was charged has an error as its answer, send the
batch ID and the index of every request whose answer is an error. Pool does not charge each request by
itself, so the amount is agreed with you. If the results could not be read in the time for reading,
because the sealing key was lost, an answer is gone for good, or the results came only when that time
was over, the batch ID is enough, and the whole charge is given back. One read that broke off does not
show that an answer is gone. Never send the job file, a key or any content.

## Provider selection and privacy

Typed filters avoid misspelled privacy promises:

```java
ChatRequest request = ChatRequest.builder()
        .model("z-ai/glm-5.2")
        .message("user", "Review this contract clause")
        .provider(ProviderPreferences.confidential())
        .build();
```

Available hard filters:

```java
ProviderPreferences.zeroDataRetention(); // provider.min_privacy = "zdr"
ProviderPreferences.confidential();      // confidential compute plus provider E2EE
ProviderPreferences.unitedStates();      // US-headquartered provider
```

Compose routing controls when needed:

```java
ProviderPreferences preferences = ProviderPreferences.builder()
        .only("tinfoil", "phala")
        .order("tinfoil", "phala")
        .minimumPrivacy("confidential")
        .allowFallbacks(true)
        .sort("throughput")
        .usage("credits")
        .build();
```

`confidential` is stronger than ZDR. It requires provider-side confidential compute and
provider-side end-to-end encryption and fails closed when no eligible route exists.

## Workspaces, retries, and idempotency

```java
TrustedRouterClient client = new TrustedRouterClient(TrustedRouterOptions.builder()
        .apiKey(System.getenv("TRUSTEDROUTER_API_KEY"))
        .workspaceId("workspace-id")
        .maxRetries(2)
        .build());

CallOptions call = CallOptions.builder()
        .workspaceId("different-workspace")
        .idempotencyKey("job-42-step-7")
        .build();
```

Workspace overrides are sent as `X-TrustedRouter-Workspace`, never in the prompt body. Mutating
SDK operations receive an automatic idempotency key when the caller does not provide one. Retries
use exponential backoff with jitter and honor numeric `Retry-After` values.

## Timeouts

`chatCompletions`, `responses`, `messages`, `fusion` and `synth` are not streamed: nothing arrives before the
answer is complete, and the gateway allows an answer an hour. So each attempt may take an hour. For a long
answer a stream is the better choice, since a connection that dies without a word is noticed sooner: a stream
may be silent for two minutes, or for ten when it is made from a `FusionRequest`. Other calls may take two
minutes; those of encrypted batches have limits of their own.

`TrustedRouterOptions.timeout(...)` sets the limit for the client and `CallOptions.timeout(...)` that of one
call. A `FusionRequest` looks only at the call's. `noTimeout()` is no limit.

An `OkHttpClient` of your own keeps the read timeout that you set on it for every call that is not a stream or
an encrypted batch; OkHttp's default of ten seconds counts as not set. A stream may be silent for as long as the
SDK's timeout allows, whatever the client's read timeout is: use `CallOptions.timeout(...)` there. Only with
`noTimeout()` does the client's read timeout hold for streams too. If your client has a call timeout, an answer
may take two minutes instead of an hour (ten from a `FusionRequest`), unless you set a timeout as above.

## Domain failover

`DEFAULT_API_BASE_URL` is one name on one DNS provider, and the domain sits above every cloud
behind it. A zone that stops answering, a registrar lock, or a resolver handing out a stale record
takes the API down no matter how many regions are healthy.

`ALIAS_API_BASE_URLS` — `api.allyrouter.com` and `api.uptimerouter.com` — are exact aliases of the
primary, on separate domains served by separate DNS providers, resolving to the same attested
enclaves. The transport walks them in order after the primary, so a healthy deployment never
touches them. Nothing to configure; it is on by default.

Failover changes host only on connection failures and on `502`, `503`, or `504`. A `500` means a
server received and processed the request. You are not charged twice for it — authorization is
idempotent per `Idempotency-Key` and settlement happens once — but the work would run a second
time, so the answer could differ and TrustedRouter pays the provider again. A 500 is retried on
the same host.

Aliases are used only for the default `baseUrl`. A custom one — a private deployment, a test
server, a regional pin — is never rewritten. Call `.regionalFailover(false)` to keep every attempt
on a single host. The control plane always uses the single configured `controlBaseUrl`.

## Client telemetry

The SDK reports content-free reliability facts so TrustedRouter can measure availability from
the client's side (contract v1, `docs/client-telemetry.md` in `Lore-Hex/quill-router`). Two
channels, both closed-vocabulary by construction — no prompts, outputs, raw hostnames, keys, or
user identifiers ever leave (request correlation uses the bounded server-issued rlog id):

- **Header** — every inference attempt carries `x-tr-client` (`v=1;a=0;s=0`, plus the previous
  attempt's outcome on retries).
- **Beacon** — a daemon thread, started on the first recorded call, posts bounded batches of
  exact per-minute counters and sampled request events to
  `POST https://trustedrouter.com/v1/client-events` from its own single-shot HTTP client. It
  never rides the engine, the retry loop, or an injected `OkHttpClient`, and it never retries a
  flush. Failures, retried calls, and calls slower than 30 s are always kept; healthy
  first-attempt successes are sampled at `telemetrySampleRate` (default 1%).

```java
TrustedRouterClient client = new TrustedRouterClient(TrustedRouterOptions.builder()
        .apiKey(System.getenv("TRUSTEDROUTER_API_KEY"))
        .telemetry(Boolean.TRUE)          // explicit; default follows the rules below
        .telemetrySampleRate(0.01)        // random sampling of healthy successes
        .build());
try {
    client.chatCompletions(ChatRequest.builder().message("user", "hi").build());
} finally {
    client.close();                       // one bounded (2 s) flush, then the worker stops
}
```

Telemetry defaults on only for TrustedRouter's own inference and control hosts; custom base
URLs default off. If telemetry is explicitly enabled with a custom inference URL, its raw
hostname is never emitted (the host field is the closed-vocabulary `unknown`). Precedence:
`telemetry(...)` >
`TRUSTEDROUTER_TELEMETRY=0|false|off|no` > `DO_NOT_TRACK=1` > default. Opting out disables the
header and the beacon together. Set `TRUSTEDROUTER_TELEMETRY_DEBUG=1` to echo every batch to
stderr before it is sent. `close()` (or try-with-resources) performs the final flush; a JVM
shutdown hook does the same for clients that were never closed.

## Errors

```java
try {
    client.chatCompletions(request);
} catch (RateLimitException error) {
    System.err.println(error.getLayer());  // router, gateway, or provider
    System.err.println(error.getSource()); // selected upstream when supplied
    System.err.println(error.getRetryAfterSeconds());
} catch (AuthenticationException error) {
    // Invalid or disabled TrustedRouter key.
} catch (TrustedRouterException error) {
    // Other typed API, gateway, provider, or transport failure.
}
```

Error payloads are preserved. Prompts, outputs, API keys, and BYOK keys are never added to SDK
logs because the SDK has no request-body logger.

## Exact money

Costs are integer microdollars in response usage. Checkout amounts are decimal strings. Do not use
`double` for billing:

```java
Long costMicrodollars = completion.getUsage().getCostMicrodollars();

CheckoutResponse checkout = client.billingCheckout(BillingCheckoutRequest.builder()
        .amount("25.000001")
        .paymentMethod("stripe")
        .build());
```

## Attestation

```java
TrustRelease release = client.trustRelease();
AttestationPolicy policy = AttestationPolicy.fromTrustRelease(release);
GatewayAttestation attestation = client.verifyGatewayAttestation(policy);
```

The verifier checks the Google signature, issuer, audience, expiration, production debug state,
Confidential Space software identity, Secure Boot, confidential hardware class, published image
digest/reference, a fresh nonce, and the TLS leaf certificate returned by the exact attestation
request. Debug Confidential Space workloads are rejected by default.

`AttestationVerifier.verify` also accepts caller-supplied RFC 9266 TLS exporter bytes through
`AttestationVerificationOptions.tlsExporter(...)`. Java runtimes before JDK 25 do not expose a
standard TLS exporter API, so applications requiring exporter-bound verification should supply
the exporter from their TLS provider or use the TrustedRouter Go verifier. Do not describe a
certificate-only Java verification as exporter-bound.

## Inference receipts

`ReceiptVerifier` verifies compact or flattened inference-receipt JWS values in fail-closed order.
The expected issuer is required and pinned after canonical HTTPS-origin normalization (lowercase
host, no default port or trailing slash). Pass the exact bytes held by the caller; JSON and SSE
content are never normalized:

```java
ReceiptVerificationOptions options = ReceiptVerificationOptions.builder(
        "https://api.trustedrouter.com")
        .requestBody(requestBytes)
        .responseBody(responseBytes)
        .attestationDocument(attestationBytes)
        .expectedNonce(nonce)
        .maxAgeSeconds(300)
        .build();
ReceiptClaims claims = ReceiptVerifier.verifyReceipt(compactJws, options);
```

Request and response bindings are required by default. For deliberate signature-only inspection,
pass `requireBindings(false)`; otherwise missing traffic throws `MissingBindingException`. An
invalid or mismatched issuer throws `ReceiptIssuerException`. Attestation verification is
independently required by default.
Compact receipts carry only an attestation hash, so callers must pass the exact pinned evidence with
`attestationDocument(...)` or explicitly select verification without attestation with
`requireAttestation(false)`; both escape hatches must be explicit when neither traffic nor
attestation evidence is supplied. The
`/receipt-attestation` endpoint serves a per-instance document: callers should retry that fetch
until its SHA-256 matches the receipt's `att_sha256` claim. A document supplied for a flattened
receipt must exactly match its embedded evidence. For streaming responses, wrap the raw response
`InputStream` in `ReceiptCapture`, read through the wrapper, then call `verify(...)`; it retains the
exact SSE wire bytes, discovers the flattened receipt event, and checks its position and hash.

For GCP evidence, the default path reads the public trust release and Google's JWKS. The
`gcpAttestationOptions(...)` builder method accepts the existing attestation options so callers can
supply release pins and pre-fetched JWKS for a fully offline check. An explicitly declared unknown
attestation kind always fails with `UnsupportedAttestationException`; it is never silently skipped.

## Raw and extensible APIs

Typed response objects retain the complete top-level JSON through `getRaw()`. Request builders
accept arbitrary JSON parameters for newly introduced provider fields. Low-level `request` and
`rawRequest` methods are also available.

Low-level paths must be relative. This prevents an accidental API-key-bearing request to a foreign
absolute URL. Status and trust metadata have dedicated credential-free absolute fetches.

## Build

```bash
./gradlew clean check javadoc -PlocalPublication
```

CI compiles with JDK 17 and emits Java 17 bytecode. It runs on Linux, macOS, and Windows, compiles
all Java and Kotlin examples against the built JAR, extracts README/docs code fences,
checks Javadocs with full doclint and zero warnings, and enforces the starting coverage floor.
`check` also publishes to Maven Local, asserts all publication file lists and metadata,
and runs a temporary Gradle consumer against a loopback fake server.
`-PlocalPublication` builds without a signing key, as our releases do.

The credential-free production trust smoke verifies public status, release metadata, and a fresh
gateway attestation:

```bash
./gradlew runPublicTrustSmoke
```

`./gradlew runAuthenticatedSmoke` additionally verifies chat and Responses, streaming and
non-streaming, when `TRUSTEDROUTER_API_KEY` is set. These live smokes are separate from deterministic
CI tests.

See [PARITY.md](PARITY.md) for endpoint coverage and [RELEASING.md](RELEASING.md) for how
releases are published.

## License

Apache License 2.0. See [LICENSE](LICENSE).
