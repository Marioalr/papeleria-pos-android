# Papelería POS para Android

La app Android de [Papelería POS](https://github.com/Marioalr/papeleria-pos): con la cámara del celular se escanea lo
que hoy pasa por el lector de la caja.

> **Alcance: lo máximo en un Pixel 8 Pro.** El escáner lee EAN-13, UPC-A, UPC-E, EAN-8, ITF-14, Code 128 y QR, guía
> para que el código se lea (muévete, acércate, aléjate, mantén firme, luz, reflejo) y confirma cada lectura con
> vibración y verde (el bip, si se enciende). Aquí se exprime y se mide en un solo celular, el equipo de referencia. El
> [plan](docs/plan.md) tiene las decisiones y la línea base.
>
> **Conectada al POS desde la 0.4.0** ([cambios](CAMBIOS.md)): el celular se da de alta como una caja más y lleva la
> copia del catálogo de esa caja; arma tickets y los manda a una caja, revisa precios, cobra (0.5.1), puede estar enlazado
> a dos sucursales (0.5.5), manda lo contado a una caja (0.5.6) y agrega las impresiones por cobrar (0.5.8). Es de uso
> personal (el dueño o alguien de igual confianza).
>
> **Un ticket se cobra una sola vez** (auditoría 2 del POS, A5-01 a A5-03; desde la 0.5.10, con el POS de
> Marioalr/papeleria-pos#325). El Id del ticket se guarda con él y cambia solo cuando se cobra o se vacía. Después de un cobro
> sin respuesta, «Cobrar» primero le pregunta al POS por ese Id; si no se sabe (sin red, o un POS sin esa pregunta), el ticket
> se queda «en duda» con el mismo Id y cobrarlo otra vez no lo cobra dos veces. Una venta que cancelaron en la caja no se vuelve
> a cobrar (con el POS de Marioalr/papeleria-pos#337). La 0.5.11 (#44, sin publicar) lo cierra también al volver a abrir la app:
> nada sale a cobrar ni a una caja sin quedar guardado antes en el celular, y un ticket ya cobrado se reconoce al abrirla. Lo
> que se escanea mientras sale un cobro, un ticket a una caja o un conteo se queda en la lista.
>
> **La red:** solo habla con la caja principal de la sucursal en uso, en una dirección privada (`caja/RedLocal.kt`), por TLS
> y solo con la llave de la caja principal que guardó al darse de alta (`caja/LlaveFijada.kt`); por HTTP, solo con una caja
> principal de antes que prueba quién es con la firma de esa llave, y nunca después de haber hablado cifrado con ella. El
> alta ya solo va cifrada. Fuera de la tienda sale solo para actualizarse, a GitHub, por HTTPS y cuando el dueño toca
> «Buscar versión nueva» (`actualizar/ClienteGithub.kt`). **Sus permisos** (`app/src/main/AndroidManifest.xml`): la
> cámara, la vibración, Internet (para la caja), el estado de la red (para detectar cambios de Wi-Fi), la huella (para
> entrar) e instalar su propia actualización; nada más. En `Siguiente` ([cambios](CAMBIOS.md#siguiente-sin-número-todavía),
> #49 y #50) se suman el acuerdo de versiones, lotes para tickets y conteos grandes, solo efectivo en piloto, reintentos ante
> fallas pasajeras del Keystore, vigilancia de red y deltas parciales de existencias.

## Desarrollo

Requiere el SDK de Android (API 37) y JDK 17 o más nuevo; el de Android Studio sirve:

```
export JAVA_HOME=/opt/android-studio/jbr
./gradlew test assembleDebug
```

El APK de prueba queda en `app/build/outputs/apk/debug/app-debug.apk`. Instalarlo en un celular conectado por USB (con
la depuración USB activada):

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Para medir rendimiento sirve el de release (el de depuración de Compose es más lento):

```
./gradlew :app:assembleRelease
```

Sale firmado si en la PC está la llave del proyecto (`~/.config/papeleria-pos-android/firma.properties`, fuera del
repo); si no, sin firmar. Cada PR y cada versión los arma GitHub Actions (flujo «Android») con la llave guardada como
secretos: los APK quedan como artefacto de la corrida y, con una etiqueta `vX.Y.Z`, el firmado se adjunta a la versión.

Cómo probar sin celular (emulador con un código como cámara, pruebas instrumentadas, banco de pruebas) y con cualquier
código de barras: [pruebas](docs/pruebas.md).

## Módulos

| Módulo | Qué tiene |
|---|---|
| `nucleo` | Kotlin puro, probado en la JVM: verificación de GTIN, codificadores, escenas sintéticas, geometría, localizador, guía, validación y consenso, búsqueda en el catálogo |
| `escaner` | Android: la cámara (CameraX), los motores (ML Kit y zxing-cpp) y la pantalla del escáner con su guía, bip y vibración |
| `pos` | Kotlin puro, probado en la JVM: lo del núcleo del POS que el celular hace igual que la caja, portado del C# con sus pruebas y comparado contra él: la búsqueda del catálogo (pedazos de palabra, error de dedo, sinónimos, familias y el orden en español) y el cálculo del precio (escalas de mayoreo, presentaciones y promociones) |
| `app` | La app: la pantalla principal con Precio, Ticket y Conteo y el botón rápido, la búsqueda, la conexión con la caja principal del POS (el alta como caja, la copia del catálogo y sus cambios, la huella al entrar), el verificador sobre el bloqueo (el mosaico «Precio»), los accesos directos del ícono y Ajustes, con las herramientas de medición (sesión de prueba con CSV, banco de pruebas, pruebas de estrés y los productos de prueba) |
| `baselineprofile` | Genera el perfil de arranque (Baseline Profile y Startup Profile) que precompila la apertura |
| `benchmark` | Macrobenchmark de la apertura: frío, tibio y caliente hasta el primer cuadro analizado |

## Documentos

| Documento | Contenido |
|---|---|
| [Plan](docs/plan.md) | Alcance (el Pixel 8 Pro), decisiones, forma de trabajar (en la tienda solo sábado y domingo), versiones, entregas y la línea base con sus experimentos |
| [Propuesta de interfaz](docs/propuesta-interfaz.md) | La app conectada al POS (fase 2), entregada por partes desde la 0.4.0; la 0.5 (2026-11-22) cambió la pantalla principal con el visto bueno del dueño. Los modos Precio, Ticket y Conteo sobre el escáner, el botón rápido con su gesto, las impresiones, mandar a una caja, contar (toda la propuesta, aunque se entrega después del piloto), quién tiene la app, sin red, lo que pide al POS y las entregas; con un [prototipo](docs/propuesta-interfaz/prototipo.html) que se abre con doble clic |
| [El escáner](docs/escaner.md) | Cómo lee, cómo guía y cómo confirma: cámara, motores, localizador, umbrales y estados |
| [Investigación](docs/investigacion-escaner.md) | Motores, APIs, UX y pruebas, con fuentes verificadas el 2026-10-09 |
| [Pruebas](docs/pruebas.md) | Pruebas automáticas, emulador, banco de pruebas y pruebas con cualquier código |
| [Pruebas en tienda](docs/pruebas-en-tienda.md) | La guía del fin de semana: qué se prepara, qué se mide y cómo se exporta |
| [Cambios](CAMBIOS.md) | Qué trae cada versión |
