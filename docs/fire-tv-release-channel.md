# Canal de actualización Fire TV
La 0.17.1 para Fire TV usa `dev.openstream.tv` y fue firmada con una clave de prueba distinta de la edición estable. La APK de este piloto se instala al lado de ambas con el identificador `dev.openstream.tv.firetvpreview`. No desinstales la original para probarla.

- El canal estable continúa consultando `main/update.json`.
- Fire TV Preview consulta `fire-tv-preview-feed/update.json`; solo ofrece una APK de su mismo identificador y certificado cuando el código de versión es superior. Android comprueba la firma al instalar.
- El manifiesto de prueba se publica después de descargar y verificar el binario, el icono y su certificado en CI. El manifiesto y las sumas se publican junto al APK.
- La APK inicial de este canal usa firma de prueba de CI. No se debe ofrecer como actualización de 0.17.1. Para futuras actualizaciones sobre una instalación existente, conserva la clave con la que se firmó esa instalación. No compartas archivos de claves ni contraseñas en chats, issues o repositorios.

Para reemplazar 0.17.1 sin perder las listas: compila con `./gradlew -PfireTvLegacyUpgrade=true assembleTvRelease` (sin propiedad preview) usando el almacén, alias y contraseñas originales mediante la configuración local de firma. Antes de publicar comprueba con `apksigner verify --print-certs` que coincide con la APK 0.17.1 instalada y que el identificador sigue siendo `dev.openstream.tv`. No apuntes el catálogo estable a un APK firmado con la clave de la 0.17.1: la edición estable usa otra. La primera actualización de una 0.17.1 al nuevo canal debe instalarse manualmente con firma compatible; después, la versión nueva lee `fire-tv-legacy-feed/update.json`; publica allí únicamente un APK con el identificador original y el mismo certificado de la 0.17.1.

Prueba en Fire TV: abre Mis apps y verifica la imagen del lanzador. Reproduce una película que permita buscar y pulsa OK o ↓ para mostrar la barra. En un título sin sonido, comprueba Audio en modo PCM compatible y en Salida automática. En Ajustes → Buscar actualización ahora, confirma que indica la versión instalada, publicada y el canal.
