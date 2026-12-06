# Propuesta: escanear dentro de «Fotos de productos»

Escrita el 2026-12-06 para la 0.5.12. **Aprobada por el revisor el 2026-12-06 con cuatro cambios (C1–C4, ya puestos abajo).** La pidió el dueño: en lugar de escanear en la venta para que el
producto salga primero, se escanea dentro de Fotos.

## Para qué

Hoy, para ponerle foto a un producto que se tiene en la mano, hay dos caminos y los dos estorban:

- **Buscarlo por nombre** en la lista de Fotos: lento, y con nombres parecidos es fácil equivocarse de producto.
- **Escanearlo en la venta y luego abrir Fotos** (Este celular › Fotos de productos): sale arriba como «Lo último que
  escaneaste». Pero el escaneo entra al ticket (o al conteo), hay que quitarlo después, y por cada producto hay que ir y
  volver entre la venta y Fotos.

Con esto, en Fotos se escanea el código y se abre la ficha de ese producto, lista para «Tomar foto». Para fotografiar un
anaquel completo queda así: escanear, tomar la foto, regresar, siguiente.

## Cómo se ve

```
┌──────────────────────────────────────────┐
│ ←  Fotos de productos                     │
│ ┌──────────────────────────────────────┐ │
│ │        visor del escáner (~40 %)      │ │  el mismo escáner de la venta
│ │  «Escanea el producto para su foto»   │ │
│ └──────────────────────────────────────┘ │
│ 312 de 1458 productos con foto            │
│ [ Nombre o código                     ]   │
│ ☑ Solo los que no tienen foto             │
│ ▢ Cuaderno profesional raya 100 h …       │  la lista, como hoy
│ ▢ …                                       │
└──────────────────────────────────────────┘
```

- **Escanear un código:**
  - Si es de un producto de la copia, se abre directo su ficha («Tomar foto», «Elegir del celular», «Quitar la foto»),
    con la vibración de siempre.
  - Si es de **varios productos** (el mismo código en dos), la lista se filtra por ese código para elegir uno.
  - Si **no está** en la copia: «7509… no está en la copia del catálogo», con la lista abierta para buscar por nombre.
    Nada entra a ningún lado.
- **Al regresar de la ficha** a la lista, el visor vuelve a escanear. Con un código todavía a la vista, se aplica la regla
  de siempre («Ya leído: retíralo para leerlo otra vez»), así que no se reabre solo la ficha que se acaba de cerrar.
- **La lista, la búsqueda y «Solo los que no tienen foto»** quedan igual. «Lo último que escaneaste» de la venta sigue
  saliendo arriba: no estorba y ayuda a quien ya lo hacía así.

## Lo que no cambia

- **Lo escaneado en Fotos nunca entra al ticket ni al conteo,** ni cambia el modo. Mientras Fotos está abierta, la lectura
  va solo a Fotos. Una prueba lo cuida: escanear en Fotos con un ticket y un conteo abiertos y que los dos queden igual.
- **«Tomar foto» sigue abriendo la cámara del sistema,** que da mejor foto: enfoque, flash y HDR. El escáner suelta la
  cámara al abrirla, porque la app pasa a segundo plano, y la vuelve a tomar al regresar.
- **La foto se manda igual** (`Fotos.poner`): se achica y va solo a la caja principal.
- **Sin alta no hay copia,** así que tampoco hay visor: el mismo aviso de hoy.
- **El POS no cambia.**

## Cómo se hace

- **C1. Un controlador propio para Fotos,** como el del escaneo rápido. No es el de la venta (`vm.controlador`), por tres
  razones:
  - `ControladorCamara.abrir` guarda la proporción del visor con el nombre de su pantalla. Fotos usa el suyo
    (`PANTALLA_FOTOS`), así que su visor del 40 % no pisa la proporción de la principal, con la que se enlaza temprano al
    abrir la app.
  - Lo leído en Fotos no pasa por `EscanerViewModel.alLeer`: no entra a la sesión de prueba ni a aperturas.csv.
  - **Las lecturas de Fotos van solo a Fotos por construcción.** No hay un destino que cambiar y devolver, así que ningún
    camino (Atrás, «Abrir la app» desde el escaneo rápido, el velo de la huella, la pantalla recreada con Fotos guardada)
    puede dejarlo apuntando mal. La cámara de la venta ya está apagada fuera de la principal (`CicloPropio`).
  - El controlador vive en `FotosViewModel`. Al salir de Fotos se cierra (`cerrar`) y suelta el motor; al volver, `abrir`
    lo revive.
- **C2. Del código a la ficha:**
  - El producto se busca con la regla de los códigos de la venta (GTIN, UPC con su cero, presentaciones), con los productos
    de la copia (`FuenteDeProductos`, como el escaneo rápido).
  - **La ficha que se abre es la de la variante** (`cobro.presentacion.varianteId`): escanear un paquete abre la foto de su
    producto.
  - Si el código está en el catálogo pero su variante no está en la lista de Fotos (`copia.productos`), sale el mismo
    mensaje que cuando no está, y no se abre nada.
  - **«De varios»** filtra la lista por los productos que dio el código (el conjunto de sus claves), no escribiendo el
    código en el buscador: las variantes de UPC y EAN no coincidirían como texto.
  - **Un escaneo no mira «Solo los que no tienen foto».** Un producto que ya tiene foto abre su ficha (para cambiarla), y la
    lista de «de varios» lo enseña aunque la casilla esté marcada.
- **C3. No reabrir la ficha recién cerrada.** Mientras la ficha está abierta, el visor sale de la composición, así que la
  cámara se apaga y vuelve a empezar al regresar. Al volver a empezar, el analizador olvida «Ya leído: retíralo»
  (auditoría 2, A5-O02). Por eso Fotos ignora el código de la ficha recién cerrada hasta que pase una de dos cosas:
  - se lea otro código;
  - el código salga de la vista, es decir, medio segundo de cuadros sin código (`ESCANEANDO`).
  Mientras se ignora, la lectura se confirma en el visor, pero no abre nada.
- **C4. El teclado y la letra grande:**
  - Mientras el buscador tiene el foco (con el teclado arriba), el visor se esconde y la lista ocupa todo. Vuelve al soltar
    el foco o al bajar el teclado.
  - La lista tiene un alto mínimo: con la letra más grande, el visor se achica antes de dejarla sin lugar.
- **Pruebas:**
  - JVM: lo leído abre su ficha (también la de un paquete, la de su variante); el de varios filtra por sus productos, aun
    con «Solo los que no tienen foto»; el que no está, y el que está en el catálogo pero no en la copia, lo dicen y no abren
    nada; la ficha recién cerrada no se reabre hasta que el código sale o se lee otro.
  - Escanear en Fotos con un ticket y un conteo abiertos, y que los dos queden igual.
  - Compose: el visor arriba y la lista abajo, también con la letra grande; el visor se esconde con el buscador enfocado.
  - Emulador: con el cartel de un código de la base de prueba a la vista todo el tiempo, escanear, ver la ficha, regresar y
    que no se reabra.
- **Versión 0.5.12.** `CAMBIOS.md` y `docs/pruebas.md` al día.

## Correcciones de la revisión del PR (R1–R4)

- **R1. El escáner de Fotos no existe hasta que se abre Fotos.** El controlador se crea con `FotosViewModel.encender()` al
  componerse Fotos y se cierra y se olvida con `soltar()` al salir. Antes se creaba con la app y calentaba un segundo motor
  en cada apertura en frío. Los ajustes guardados (sonido, vibración, motor) se leen al encender, no una vez por proceso.
- **R2. Cada lectura usa los productos de ahora** (`FuenteDeProductos.listo`, ya armados), no los de la primera lectura.
  Con otra copia o con otra sucursal en uso, el código se busca con los suyos.
- **R3. El primer tramo tolera 2 s.** Al volver de la ficha, el primer tramo de cuadros sin código necesita 2 s para
  contar como «salió de la vista»: la cámara recién encendida puede tardar en encontrar el código que sigue ahí. Después,
  medio segundo, como siempre. Falta medir en el Pixel cuánto tarda de verdad: ver N1.
- **R4. La lectura se consume.** La pantalla la atiende y se la regresa al ViewModel (`atendida`). No se compara un número
  guardado contra un contador que vuelve a empezar si Android mata la app mientras la cámara del sistema toma la foto.
- **Bajo:** el aviso de «no está» y la lista de «de varios» se guardan igual (`remember`), porque son de esa lectura.

## Notas de la revisión

- **N1.** La cámara se enciende cada vez que se abre Fotos y cada vez que se cierra una ficha. Falta medir en el celular
  dos tiempos: cuánto tarda en encenderse y, con el producto en la mano, cuánto tarda en leerlo otra vez al volver de la
  ficha (eso confirma los 2 s de R3). En el emulador solo sirve para comparar.
- **N2.** La 0.5.12 sale de un main que ya trae la 0.5.11 (cobrar exacto), que no está publicada. Publicar es decisión del
  dueño: ni aquí ni en `CAMBIOS.md` se dice que la 0.5.12 se puede publicar sola.

## Lo que contestó la revisión

1. **El visor arriba (~40 %),** no un botón «Escanear»: es lo que pidió el dueño y ahorra un toque por producto (con C4
   para el teclado).
2. **Al volver de la ficha, el visor sigue escaneando con la lista debajo** (con C3 para la ficha recién cerrada).
