# Validación de audio bajo demanda en Fire TV

1. Instala la APK de prueba **Player Preview** al lado de tu instalación actual. No desinstales la original. La APK de prueba tiene otro identificador y no comparte listas ni preferencias.
2. En la edición de prueba carga una fuente que puedas reproducir. Revisa un vídeo con AAC, uno con AC-3/E-AC-3 y otro con varias pistas de audio. Abre el menú con OK y elige **Audio**. Comprueba que se muestra el idioma y el códec.
3. En el título problemático comprueba que la pista está seleccionada, que se oye con normalidad y que avanzar/retroceder mantiene el audio. Prueba tanto con el televisor directo como con la barra/AVR si lo usas. Cambia a **Salida automática** y vuelve a **Compatibilidad Dolby** para comprobar si la diferencia está en la salida. El cambio conserva el punto de reproducción y la pausa, y vuelve a seleccionar la pista automáticamente.
4. Si el título sigue sin sonar, anota el modelo de Fire TV, el códec e idioma que indica **Audio**, qué dispositivo reproduce el sonido (TV o barra/AVR) y en qué modo falla. No compartas direcciones de listas ni credenciales.

Para generar una muestra propia con dos pistas sin utilizar contenido externo:

```sh
ffmpeg -f lavfi -i testsrc2=s=640x360:r=24 -f lavfi -i sine=frequency=440:sample_rate=48000 \
  -f lavfi -i sine=frequency=880:sample_rate=48000 -t 12 -map 0:v -map 1:a -map 2:a \
  -c:v libx264 -pix_fmt yuv420p -c:a:0 eac3 -c:a:1 aac \
  -metadata:s:a:0 language=spa -metadata:s:a:1 language=eng test-eac3-aac.mkv
```

Para compilar la prueba: `./gradlew -PfireTvPlaybackPreview=true testTvDebugUnitTest assembleTvDebug`.

La ruta PCM utiliza los decodificadores del dispositivo; no añade códecs ni pistas que la fuente no ofrezca.
