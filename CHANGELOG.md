# Historial de cambios

## 0.17.5-fire-tv

- Decodificación alternativa de E-AC-3 en PCM compatible en películas y series de Fire TV, incluso cuando el equipo no ofrece un decodificador adecuado. El vídeo, móvil y directo no usan esta extensión.
- La edición de prueba se instala aparte como OpenStream Fire TV Audio.

## 0.17.4-fire-tv

- La barra aparece al empezar una película o episodio y se abre desde el mando con OK o ↓.
- Modo PCM compatible con mezcla estéreo para audio multicanal 3–6, y diagnóstico de códec de pistas que el equipo no admite.
- Icono PNG de lanzador y banner TV declarados de forma explícita.
- Catálogo de actualizaciones propio para Fire TV Preview, con comprobación del paquete, firma y canal visible.

## 0.17.3-fire-tv

- Barra de reproducción para películas y series: posición y duración total, navegación con mando y arrastre en pantallas táctiles.
- Conserva los saltos de diez segundos, la selección de audio y subtítulos, y la mejora de Dolby incluida en la versión anterior.

## 0.17.2-fire-tv

- Películas y series: prioriza la salida PCM para AC-3 y E-AC-3 cuando el dispositivo puede decodificar el formato. No cambia la reproducción en directo.
- El menú Audio identifica el códec y permite cambiar la salida sin perder la posición.

## 0.16.0 — 2026-11-13

- APK independiente para teléfonos y tablets Android, con catálogo adaptable, navegación táctil y controles de reproducción en pantalla.
- Gestión de fuentes M3U, Xtream y archivos locales, favoritos, categorías y guía XMLTV en la edición móvil.
- Edición Android TV y Fire TV con su interfaz de mando, identificador y firma de actualización.

## 0.15.0 — 2026-11-13

- Portada y navegación renovadas, con logos también en el catálogo y el selector del reproductor.
- Ocultación reversible de canales y categorías completas, con preferencias de categorías por lista IPTV.
- Desactivación y reactivación de listas desde la TV y el gestor web local.
- Interruptor de EPG en Ajustes y diagnóstico automático en el menú lateral.
- Inicio más ligero, con hasta 12 canales, guía indexada y recuperación de reproducción desde la portada.

- Control web local adaptado a iPhone y Android, alojado directamente por OpenStream TV.
- Vinculación sencilla mediante código QR y código de seis cifras que el móvil recuerda.
- Alta y modificación de listas M3U y Xtream sin mostrar las credenciales guardadas.
- Prueba completa de cada fuente antes de guardarla o sustituir la activa.
- Activación, actualización y eliminación de listas desde el móvil con respuesta inmediata en la TV.
- Descubrimiento de otros dispositivos OpenStream TV conectados a la misma red doméstica.
- Aviso específico para permitir conexiones LAN cuando hay una VPN activa.
- Supervisión y recuperación automática del servidor web si Android o la VPN reinician la red.

## 0.14.0 — 2026-11-08

- Gestor de múltiples listas M3U, Xtream y archivos locales.
- Selección explícita de una única lista activa para evitar mezclar canales.
- Caché independiente por lista y actualización limitada a la fuente seleccionada.
- Migración automática de la lista existente sin perder canales ni ajustes.
- URLs y credenciales de las nuevas fuentes almacenadas cifradas en el dispositivo.

## 0.13.1 — 2026-11-03

- Primera release pública firmada para Android TV y Fire TV.
- Actualización desde el mismo repositorio público de GitHub.
- Perfil estable predeterminado: búfer de 60–180 segundos y retraso objetivo de 30 segundos.
- Credenciales Xtream protegidas con Android Keystore y copias de seguridad automáticas desactivadas.
- Compatibilidad de acceso a ajustes VPN desde Android 6.

## 0.11.1

- Versión de desarrollo histórica. No usar para instalaciones nuevas.
