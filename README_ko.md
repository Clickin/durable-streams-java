# durable-streams-java

[Durable Streams](https://github.com/durable-streams/durable-streams) 프로토콜의 Java 17+ 구현체.

이 프로젝트는 서버와 프레임워크 어댑터에 집중합니다. 새 클라이언트를 연동할 때는 [공식 Java 클라이언트](https://github.com/durable-streams/durable-streams/tree/main/packages/client-java)를 참고하세요. 기존 클라이언트 모듈도 계속 사용할 수 있습니다.

> **참고:** 이 라이브러리는 Java 17부터 사용가능하지만, **고성능 동시성 처리와 확장성을 위해 가상 스레드(Virtual Threads)를 지원하는 JDK 21 이상을 강력히 권장합니다.**

[![Build Status](https://img.shields.io/badge/build-passing-brightgreen)](https://github.com/Clickin/durable-streams-java)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

[English README](README.md)

## 빌드 모듈

- `durable-streams-core` - 프로토콜 타입 및 헬퍼
- `durable-streams-client` - JDK HttpClient 기반 클라이언트
- `durable-streams-json-spi` - JSON 직렬화 SPI (라이브러리 비종속적)
- `durable-streams-json-jackson` - Jackson 기반 JSON 모드 구현 (선택 사항)
- `durable-streams-server-spi` - 서버 저장소/정책 추상화
- `durable-streams-server-core` - 프로토콜 엔진
- `durable-streams-servlet` - Servlet 통합 헬퍼(Spring MVC 등)
- `durable-streams-spring-webflux` - Spring WebFlux 통합 헬퍼
- `durable-streams-micronaut` - Micronaut 통합 헬퍼
- `durable-streams-quarkus` - Quarkus 통합 헬퍼
- `durable-streams-ktor` - Ktor 통합 헬퍼
- `durable-streams-conformance-runner` - 적합성 테스트용 서버/클라이언트 러너

## 예제 애플리케이션

다음 모듈은 프레임워크별 어댑터로 스트림 프로토콜을 노출하며, 적합성 테스트에 사용됩니다:

- `example-micronaut` (포트 4431)
- `example-quarkus` (포트 4432)
- `example-spring-webflux` (포트 4433)
- `example-spring-webmvc` (포트 4434)
- `example-ktor` (포트 4435)

## 주요 기능 및 아키텍처

- **고성능 파일 스토리지**: Java 21+의 가상 스레드(Virtual Threads) 위에서 동기식 `FileChannel` I/O를 사용하며, 제한된 크기의 전용 I/O 실행기를 통해 플랫폼 스레드 고갈을 방지합니다.
- **파일 전송**: 바이너리 읽기는 지원 환경에서 WebFlux의 `ZeroCopyHttpOutputMessage`, Quarkus의 `PathPart` 또는 Tomcat의 sendfile을 사용합니다. TLS, 압축, 응답 래퍼에 따라 버퍼링이 필요할 수 있습니다. JSON과 SSE는 별도로 인코딩합니다.
- **비동기 쓰기**: 직접 할당한 `ByteBuffer`를 파일 채널에 바로 전달할 수 있습니다. Future를 취소해도 실제 쓰기가 끝날 때까지 버퍼를 변경하거나 재사용하지 마세요.
- **동시성 제어**: 파일 쓰기와 롱폴링 대기 등록에 같은 잠금을 사용해 동시에 발생한 쓰기나 종료 알림을 놓치지 않습니다. 잠금 개수는 고정입니다.
- **서버 적합성 테스트**: `conformance-node/`에서 `npm ci` 후 `npm run test:server`와 `npm run test:fileserver`를 실행합니다. 상위 프로젝트의 기본 테스트를 사용하며 선택 사항인 구독 API 테스트는 제외됩니다.
    - 읽기·쓰기 시 TTL 갱신, 스트림 종료, `offset=now`
    - 포크는 지정한 지점까지 데이터를 복사하므로 그만큼 저장 공간이 필요합니다. 스트림별 접근 권한이 다르면 핸들러 호출 전에 대상 쓰기 권한과 `Stream-Forked-From`의 원본 읽기 권한을 모두 확인하세요.
    - 프로듀서 중복 제거 상태는 메모리에 저장되며 서버 재시작 시 초기화됩니다.
    - 엄격한 바이트 오프셋 추적
    - JSON 메시지 스트림 (Jackson 기본값)
    - 정확한 ETag 생성 및 캐시 제어
    - 쓰기 조정을 위한 `Stream-Seq`의 올바른 처리

## 성능: 동기 vs 비동기 스토리지

개발 초기에 세 가지 스토리지 방식을 벤치마킹했습니다:
1. **블로킹 I/O** - 동기식 `FileChannel` (기준선)
2. **NIO 비동기** - 콜백 기반 `AsynchronousFileChannel`
3. **가상 스레드** - 가상 스레드 실행기로 감싼 블로킹 I/O (현재 구현)

### 벤치마크 결과

| 워크로드 | 블로킹 | NIO 비동기 | 가상 스레드 (승자) |
|----------|--------|-----------|-------------------|
| 순차 쓰기 | 기준선 | 느림 (콜백 오버헤드) | 기준선과 유사 |
| 순차 읽기 | 기준선 | 느림 (콜백 오버헤드) | 기준선과 유사 |
| 동시 읽기 | 기준선 | **1.08배 빠름** | **1.33배 빠름** ⭐ |
| 혼합 (읽기 70%, 쓰기 30%) | 기준선 | 동등 | 동등 |
| 대기 지연시간 | ~2.4ms | ~2.4ms | ~2.4ms |

### 벤치마크 결과 (Quarkus: InMemory vs Filestore)

| 지표 | InMemory p50 | InMemory p99 | Filestore p50 | Filestore p99 | 단위 |
|------|-------------|-------------|---------------|---------------|------|
| Baseline Ping | 0.828 | 1.930 | 0.812 | 2.327 | ms |
| Latency - Total RTT | 2.450 | 5.867 | 3.399 | 8.347 | ms |
| Latency - Ping | 1.033 | 2.372 | 1.063 | 2.682 | ms |
| Latency - Overhead | 1.391 | 4.393 | 2.291 | 6.795 | ms |
| Throughput - Small Messages | 34108.27 | 45143.67 | 24712.04 | 36643.46 | msg/sec |
| Throughput - Large Messages | 135.28 | 148.48 | 123.58 | 137.98 | msg/sec |

### 벤치마크 머신 사양

- CPU: 13th Gen Intel(R) Core(TM) i5-13600K (14C/20T)
- RAM: 64 GB
- OS: Windows 11 Pro (10.0.26200, build 26200)
- JDK: Temurin OpenJDK 25.0.1 LTS
- Node.js: v24.12.0
- 스토리지: WD_BLACK SN850X 2 TB

### 주요 발견사항


- **가상 스레드가 우승** - 동시 읽기 중심 워크로드에서 1.33배 빠름
- NIO 비동기는 순차 작업에서 콜백 오버헤드 발생
- 모든 구현이 유사한 대기 지연시간 (~2.4ms)
- 가상 스레드가 성능과 코드 단순성의 최적 균형 제공

### 왜 가상 스레드 + 블로킹 I/O인가?

Java의 `AsynchronousFileChannel`은 **진정한 비동기가 아닙니다**. 대부분의 운영체제(Linux의 io_uring 이전)가 네이티브 비동기 파일 I/O API를 제공하지 않기 때문에 내부 스레드 풀을 사용하여 비동기 동작을 에뮬레이션합니다. 즉:

- `AsynchronousFileChannel` = 숨겨진 스레드 풀 + 블로킹 I/O + 콜백 래퍼
- **가상 스레드** = 명시적 스레드 풀(캐리어 스레드) + 블로킹 I/O + 단순한 코드

두 방식 모두 내부적으로 스레드를 사용하므로, 가상 스레드는 콜백 복잡성을 제거하면서 **더 나은 성능**(동시 읽기에서 1.33배 빠름)을 제공합니다. 우리가 얻는 것:
- ✅ 더 단순하고 유지보수 가능한 코드
- ✅ 더 나은 성능
- ✅ 스레드 풀 크기에 대한 완전한 제어
- ✅ 숨겨진 스레드 풀 없음

**결론**: **가상 스레드 + 블로킹 I/O**를 선택했습니다. 콜백 복잡성 없이 뛰어난 동시 성능을 제공합니다.

> **참고**: 비동기 NIO 구현은 더 간단하고 빠른 가상 스레드 방식을 위해 제거되었습니다. 원본 벤치마크 코드는 커밋 [`40fba4b`](https://github.com/Clickin/durable-streams-java/commit/40fba4b432112779bd3d8ef582ded54f836f20c8)를 참조하세요.

## JSON 모드

프로토콜에서 요구하는 JSON 모드는 JSON SPI를 통해 구현됩니다. Jackson 모듈을 사용하거나 직접 코덱을 구현할 수 있습니다.

- 기본 코덱 발견은 `StreamCodecProvider`를 통한 `ServiceLoader`를 사용합니다.
- Jackson을 피하고 싶다면 `JsonCodec`과 `StreamCodecProvider`를 구현한 자체 모듈을 `application/json`용으로 제공하면 됩니다.

## RocksDB 네이티브 바이너리

RocksDB JNI는 OS별 classifier jar로 네이티브 바이너리를 제공합니다. 이 프로젝트는 빌드 크기를 줄이기 위해 런타임에 classifier를 선택합니다.

- 기본값: 현재 OS 자동 감지
- Gradle 프로퍼티로 오버라이드: `-ProcksdbClassifier=win64`
- 환경변수로 오버라이드: `ROCKSDB_CLASSIFIER=win64`

자주 쓰는 classifier: `win64`, `linux64`, `osx`.

예시:

```
./gradlew :durable-streams-server-core:build -ProcksdbClassifier=linux64
```

## 클라이언트 사용법

기본 사용법:

```java
import io.github.clickin.client.AppendRequest;
import io.github.clickin.client.CreateRequest;
import io.github.clickin.client.DurableStreamsClient;
import io.github.clickin.client.ReadRequest;
import io.github.clickin.core.Offset;

DurableStreamsClient client = DurableStreamsClient.create(); // 기본값으로 JDK 내장 HTTP client 사용

client.create(new CreateRequest(streamUrl, "application/json", null, null));
client.append(new AppendRequest(streamUrl, "application/json", null, dataStream));
var read = client.readCatchUp(new ReadRequest(streamUrl, Offset.beginning(), null));
```

커스텀 전송 계층 사용 (ServiceLoader 미사용, GraalVM 친화적):

```java
import io.github.clickin.client.DurableStreamsClient;
import io.github.clickin.client.DurableStreamsTransport;
import io.github.clickin.client.TransportRequest;
import io.github.clickin.client.TransportResponse;

DurableStreamsTransport transport = new MyHttpTransport();
DurableStreamsClient client = DurableStreamsClient.builder()
        .transport(transport)
        .build();
```

## 서버 통합 예제

다음은 공통 프레임워크에 프로토콜 핸들러를 연결하는 예제입니다. `durable-streams-conformance-runner`에서 사용된 것과 동일한 핸들러 흐름을 따릅니다.

### Javalin

```java
import io.github.clickin.server.core.CachePolicy;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.HttpMethod;
import io.github.clickin.server.core.InMemoryStreamStore;
import io.github.clickin.server.core.ResponseBody;
import io.github.clickin.server.core.ServerRequest;
import io.github.clickin.server.core.ServerResponse;
import io.github.clickin.server.core.SseFrame;
import io.github.clickin.server.spi.CursorPolicy;
import io.javalin.Javalin;
import io.javalin.http.Context;

import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore())
        .cursorPolicy(new CursorPolicy(Clock.systemUTC()))
        .cachePolicy(CachePolicy.defaultPrivate())
        .longPollTimeout(Duration.ofSeconds(25))
        .sseMaxDuration(Duration.ofSeconds(60))
        .build();

Javalin app = Javalin.create();
app.get("/*", ctx -> handle(ctx, handler));
app.post("/*", ctx -> handle(ctx, handler));
app.put("/*", ctx -> handle(ctx, handler));
app.delete("/*", ctx -> handle(ctx, handler));
app.head("/*", ctx -> handle(ctx, handler));
app.start(4437);

static void handle(Context ctx, DurableStreamsHandler handler) throws Exception {
    ServerRequest request = new ServerRequest(
            HttpMethod.valueOf(ctx.method().name()),
            URI.create(ctx.fullUrl()),
            toHeaders(ctx),
            bodyOrNull(ctx)
    );

    ServerResponse response = handler.handle(request);
    ctx.status(response.status());
    for (Map.Entry<String, List<String>> e : response.headers().entrySet()) {
        for (String v : e.getValue()) {
            ctx.header(e.getKey(), v);
        }
    }

    if (response.body() instanceof ResponseBody.Empty) {
        return;
    }
    if (response.body() instanceof ResponseBody.Bytes bytes) {
        ctx.result(bytes.bytes());
        return;
    }
    if (response.body() instanceof ResponseBody.Sse sse) {
        ctx.contentType("text/event-stream");
        writeSse(ctx, sse.publisher());
    }
}

static Map<String, List<String>> toHeaders(Context ctx) {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    for (Map.Entry<String, String> e : ctx.headerMap().entrySet()) {
        headers.put(e.getKey(), List.of(e.getValue()));
    }
    return headers;
}

static java.io.InputStream bodyOrNull(Context ctx) {
    long len = ctx.req().getContentLengthLong();
    return len <= 0 ? null : ctx.bodyInputStream();
}

static void writeSse(Context ctx, Flow.Publisher<SseFrame> publisher) throws Exception {
    OutputStream out = ctx.res().getOutputStream();
    CountDownLatch done = new CountDownLatch(1);
    publisher.subscribe(new Flow.Subscriber<>() {
        private Flow.Subscription subscription;
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }
        @Override
        public void onNext(SseFrame item) {
            try {
                out.write(item.render().getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (Exception e) {
                subscription.cancel();
            }
        }
        @Override
        public void onError(Throwable throwable) {
            done.countDown();
        }
        @Override
        public void onComplete() {
            done.countDown();
        }
    });
    done.await();
}
```

### Spring MVC

```java
package com.example.durable.streams.webmvc;

import io.github.clickin.server.core.CachePolicy;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.InMemoryStreamStore;
import io.github.clickin.server.spi.CursorPolicy;
import io.github.clickin.servlet.DurableStreamsServlet;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;

@RestController
public class DurableStreamController {
    private final DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore())
            .cursorPolicy(new CursorPolicy(Clock.systemUTC()))
            .cachePolicy(CachePolicy.defaultPrivate())
            .longPollTimeout(Duration.ofSeconds(25))
            .sseMaxDuration(Duration.ofSeconds(60))
            .build();
    private final DurableStreamsServlet adapter = new DurableStreamsServlet(handler);
    
    @RequestMapping("/**")
    public void handleDurableStream(ServletRequest request, ServletResponse response) throws ServletException, IOException {
        adapter.service(request, response);
    }
}
```

### Spring WebFlux

```java
package com.example.durable.streams.webmvc.webflux;

import io.github.clickin.server.core.CachePolicy;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.InMemoryStreamStore;
import io.github.clickin.server.spi.CursorPolicy;
import io.github.clickin.spring.webflux.DurableStreamsWebFluxAdapter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class RouterConfig {
    @Bean
    public DurableStreamsHandler durableStreamsHandler() {
        return DurableStreamsHandler.builder(new InMemoryStreamStore())
                .cursorPolicy(new CursorPolicy(Clock.systemUTC()))
                .cachePolicy(CachePolicy.defaultPrivate())
                .longPollTimeout(Duration.ofSeconds(25))
                .sseMaxDuration(Duration.ofSeconds(60))
                .build();
    }

    @Bean
    public DurableStreamsWebFluxAdapter durableStreamsWebFluxAdapter(DurableStreamsHandler handler) {
        return new DurableStreamsWebFluxAdapter(handler);
    }

    @Bean
    public RouterFunction<ServerResponse> durableStreamsRoutes(DurableStreamsWebFluxAdapter adapter) {
        return RouterFunctions.route()
                .add(RouterFunctions.route(req -> true, adapter::handle))
                .build();
    }
}
```

### Micronaut

```java
import io.github.clickin.micronaut.DurableStreamsMicronautAdapter;
import io.github.clickin.server.core.CachePolicy;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.InMemoryStreamStore;
import io.github.clickin.server.spi.CursorPolicy;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Delete;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.Produces;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.annotation.ExecuteOn;

import java.time.Clock;
import java.time.Duration;

@ExecuteOn(TaskExecutors.BLOCKING)
@Produces(MediaType.ALL)
@Consumes(MediaType.ALL)
@Controller("/")
final class DurableStreamsController {
  private final DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore())
          .cursorPolicy(new CursorPolicy(Clock.systemUTC()))
          .cachePolicy(CachePolicy.defaultPrivate())
          .longPollTimeout(Duration.ofSeconds(25))
          .sseMaxDuration(Duration.ofSeconds(60))
          .build();

  @Get("/{+path}")
  HttpResponse<?> get(@PathVariable("path") String path, HttpRequest<byte[]> request) {
    return handle(request);
  }

  @Post("/{+path}")
  HttpResponse<?> post(@PathVariable("path") String path, HttpRequest<byte[]> request) {
    return handle(request);
  }

  @Put("/{+path}")
  HttpResponse<?> put(@PathVariable("path") String path, HttpRequest<byte[]> request) {
    return handle(request);
  }

  @Delete("/{+path}")
  HttpResponse<?> delete(@PathVariable("path") String path, HttpRequest<byte[]> request) {
    return handle(request);
  }

  private HttpResponse<?> handle(HttpRequest<byte[]> request) {
    return DurableStreamsMicronautAdapter.handle(request, handler);
  }
}
```

### Quarkus (RESTEasy Reactive)

```java
import io.github.clickin.quarkus.DurableStreamsQuarkusAdapter;
import io.github.clickin.server.core.CachePolicy;
import io.github.clickin.server.core.DurableStreamsHandler;
import io.github.clickin.server.core.HttpMethod;
import io.github.clickin.server.core.InMemoryStreamStore;
import io.github.clickin.server.spi.CursorPolicy;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.time.Clock;
import java.time.Duration;

@Path("/")
public class DurableStreamsResource {
    private final DurableStreamsHandler handler = DurableStreamsHandler.builder(new InMemoryStreamStore())
            .cursorPolicy(new CursorPolicy(Clock.systemUTC()))
            .cachePolicy(CachePolicy.defaultPrivate())
            .longPollTimeout(Duration.ofSeconds(25))
            .sseMaxDuration(Duration.ofSeconds(60))
            .build();
  
    @GET
    @Path("{path:.*}")
    public Response get(@Context UriInfo uriInfo, @Context HttpHeaders headers) {
      return DurableStreamsQuarkusAdapter.handle(HttpMethod.GET, uriInfo, headers, null, handler);
    }
  
    @POST
    @Path("{path:.*}")
    public Response post(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
      return DurableStreamsQuarkusAdapter.handle(HttpMethod.POST, uriInfo, headers, body, handler);
    }
  
    @PUT
    @Path("{path:.*}")
    public Response put(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
      return DurableStreamsQuarkusAdapter.handle(HttpMethod.PUT, uriInfo, headers, body, handler);
    }
  
    @DELETE
    @Path("{path:.*}")
    public Response delete(@Context UriInfo uriInfo, @Context HttpHeaders headers) {
      return DurableStreamsQuarkusAdapter.handle(HttpMethod.DELETE, uriInfo, headers, null, handler);
    }
  
    @HEAD
    @Path("{path:.*}")
    public Response head(@Context UriInfo uriInfo, @Context HttpHeaders headers) {
      return DurableStreamsQuarkusAdapter.handle(HttpMethod.HEAD, uriInfo, headers, null, handler);
    }
}

```

### Ktor (Netty)

```kotlin
import io.github.clickin.ktor.DurableStreamsKtorAdapter
import io.github.clickin.server.core.CachePolicy
import io.github.clickin.server.core.DurableStreamsHandler
import io.github.clickin.server.core.InMemoryStreamStore
import io.github.clickin.server.spi.CursorPolicy
import io.ktor.server.application.Application
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.handle
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.time.Clock
import java.time.Duration

fun main() {
    embeddedServer(Netty, port = 4435, module = Application::module).start(wait = true)
}

fun Application.module() {
    val handler = DurableStreamsHandler.builder(InMemoryStreamStore())
        .cursorPolicy(CursorPolicy(Clock.systemUTC()))
        .cachePolicy(CachePolicy.defaultPrivate())
        .longPollTimeout(Duration.ofSeconds(25))
        .sseMaxDuration(Duration.ofSeconds(60))
        .build()

    routing {
        route("{path...}") {
            handle {
                DurableStreamsKtorAdapter.handle(call, handler)
            }
        }
    }
}
```

## 반응형 통합 예제 (Reactive)

### Reactor

Gradle 의존성:

```kotlin
dependencies {
    implementation("org.reactivestreams:reactive-streams-flow-adapters:1.0.2")
    implementation("io.projectreactor:reactor-core:3.7.1")
}
```

사용법:

```java
import io.github.clickin.client.DurableStreamsClient;
import io.github.clickin.client.LiveLongPollRequest;
import io.github.clickin.core.StreamEvent;
import org.reactivestreams.FlowAdapters;
import reactor.core.publisher.Flux;

DurableStreamsClient client = DurableStreamsClient.create();
Flow.Publisher<StreamEvent> pub = client.subscribeLongPoll(request);
Flux<StreamEvent> flux = Flux.from(FlowAdapters.toPublisher(pub));
```

### RxJava3

Gradle 의존성:

```kotlin
dependencies {
    implementation("org.reactivestreams:reactive-streams-flow-adapters:1.0.2")
    implementation("io.reactivex.rxjava3:rxjava:3.1.9")
}
```

사용법:

```java
import io.github.clickin.client.DurableStreamsClient;
import io.github.clickin.core.StreamEvent;
import io.reactivex.rxjava3.core.Flowable;
import org.reactivestreams.FlowAdapters;

DurableStreamsClient client = DurableStreamsClient.create();
Flow.Publisher<StreamEvent> pub = client.subscribeLongPoll(request);
Flowable<StreamEvent> flowable = Flowable.fromPublisher(FlowAdapters.toPublisher(pub));
```

### Kotlin Coroutines

Gradle 의존성:

```kotlin
dependencies {
    implementation("org.reactivestreams:reactive-streams-flow-adapters:1.0.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactive:1.9.0")
}
```

사용법:

```kotlin
import io.github.clickin.client.DurableStreamsClient
import io.github.clickin.core.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.reactive.asFlow
import org.reactivestreams.FlowAdapters

val client = DurableStreamsClient.create()
val pub = client.subscribeLongPoll(request)
val flow: Flow<StreamEvent> = FlowAdapters.toPublisher(pub).asFlow()
```
