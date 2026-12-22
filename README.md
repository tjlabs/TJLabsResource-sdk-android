# TJLabsResource-sdk-android (3.0)

TJLabs SDK 3.0 의 Resource 모듈. 단말이 있는 곳의 섹터를 jupiter-api 에 묻고, 그 섹터의 번들(zip)을 받아 단말에 풀어 둔다.
설계: `jupiter-sdk-3.0` 저장소의 `docs/Resource/design.md`, `docs/Resource/platform.md`.

## 버전

| 항목 | 값 |
| --- | --- |
| 버전 | 3.0.0 (배포 전) |
| spec.lock | `spec.lock` |
| 배포 좌표 | `com.github.tjlabs:TJLabsResource-sdk-android` |
| 패키지 | `com.tjlabs.tjlabsresource_sdk_android` |
| 의존 | TJLabsAuth-sdk-android 3.0.0 |

## 모듈 사이 API (`@OptIn(TJLabsInternalApi::class)`)

```kotlin
val resource = Resource.makeService(context, auth)
val sectors = resource.findSectors(SectorQuery.Wards(listOf("TJ-...")))   // 또는 SectorQuery.Location(lat, lng)
val bundle = resource.loadBundle(sectors.first { it.bundleVersionId != null })
bundle.readText(bundle.bundleJsonPath)            // bundle.json
File(bundle.rootDirectory, bundle.bundleJsonPath) // Android: 풀어 둔 폴더에서 바로 읽기
resource.findStoredSectors(query)                 // 네트워크가 안 될 때
```

저장 위치: `noBackupFilesDir/tjlabs-resource/{region}-{stage}/sectors/{sectorId}/{meta.json, v-<hash>/}`.

## 빌드 · 테스트

Auth 3.0 은 소스로 묶는다. 옆에 `../TJLabsAuth-sdk-android-sdk30` 이 있거나 `-Ptjlabs.auth.dir=<경로>` 를 준다.

```bash
./gradlew :sdk:testDebugUnitTest :sdk:assembleRelease
# 한국 dev 실제 호출 (키는 출력하지 않는다)
TJLABS_LIVE_PROPS=<properties 경로> ./gradlew :sdk:testDebugUnitTest --tests '*LiveDevSmokeTest*'
```

Gradle 프로젝트 group 은 복합 빌드에서 겹치지 않게 `com.github.tjlabs.resource` 다. 배포 좌표는 위 표 그대로다.
