# Sambara

Galería Android para ver fotos y videos guardados en un servidor SMB,
pensada para un NAS casero accesible por red local o VPN.

En el dispositivo la app se muestra con el nombre **Galeria**.

## Funciones

- Pantalla de configuración: servidor, recurso compartido, usuario,
  contraseña y carpeta inicial, sin valores predeterminados.
- Álbumes por subcarpeta, con portada cargada en segundo plano.
- Cuadrícula de miniaturas con caché en el dispositivo, para no descargar
  cada foto completa al hacer scroll.
- Visor a pantalla completa con swipe, zoom con doble toque y pellizco,
  y controles que se ocultan con un toque.
- Videos reproducibles dentro de la app, con controles de reproducción.
- Compartir fotos y videos con el menú normal de Android.
- Borrado de fotos, videos y carpetas solo con selección múltiple por
  presión larga, siempre con confirmación.
- Reconexión automática si la sesión SMB se cierra por inactividad.
- Interfaz en Jetpack Compose (versión 2.0), oscura y pulida, con transiciones suaves y carga tipo skeleton.

## Privacidad

Las credenciales se escriben en el dispositivo y se guardan solo ahí.
Ninguna contraseña va en el código ni en este repositorio.

## Compilar

Requiere JDK 21 y el Android SDK (platform 35, build-tools 35.0.0).

```bash
export JAVA_HOME=/ruta/a/jdk-21
export ANDROID_HOME=/ruta/al/Android/Sdk
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Instalar

- Por adb: `adb install -r app/build/outputs/apk/debug/app-debug.apk`
- O copia el APK al dispositivo y ábrelo, permitiendo instalar apps
  desconocidas.

Al abrirla por primera vez pide los datos de conexión de tu servidor SMB.

Hecho con ❤️ por WolfOfDoom
