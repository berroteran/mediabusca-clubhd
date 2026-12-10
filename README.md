# Catalogo Club-HD

Explora el catálogo de películas de Club-HD, descubre títulos y encuentra los
que te interesan desde una sola página.

![Pantalla de inicio de Catalogo Club-HD: elige la versión clásica V1 o la moderna V2](assets/landing/pantalla-inicio.png)

## ¿Qué puedes hacer?

- Recorrer las películas por letras y categorías.
- Filtrar por género, calidad, edición o puntuación IMDb.
- Consultar fichas con sinopsis, reparto y puntuaciones cuando estén disponibles.
- Descubrir películas a través de sus actores, sagas y colecciones.
- Abrir los enlaces a las publicaciones de cada película en Club-HD.

En **V2**, la sección **Lo tengo** y las marcas de película indican una
coincidencia con Jellyfin, independientemente de la resolución. En **V1** y
en las marcas individuales de cada enlace se exige la resolución exacta.

## Dos versiones, el mismo catálogo

En la pantalla de inicio puedes elegir cómo prefieres navegar:

- **V1 · Clásica:** listas compactas para tener muchos títulos a la vista.
- **V2 · Moderna:** una presentación visual con pósteres y fichas de películas.

Las dos versiones muestran el mismo catálogo. Elige la que te resulte más cómoda.

## Cómo empezar

1. Descarga el repositorio desde **Code → Download ZIP** y extrae la carpeta completa.
2. Haz doble clic en **index.html** para abrir la pantalla de inicio.
3. Elige **Clásica** o **Moderna** y espera a que termine de cargar el catálogo.

Para consultar no necesitas instalar programas: basta con un navegador actual.
Las imágenes, los vídeos externos y las publicaciones de Club-HD necesitan
conexión a Internet.

## Estadísticas

Abre [estadisticas.html](estadisticas.html) para consultar el catálogo que
cargan V1 y V2. En Windows, `Estadisticas.bat` consulta también la base privada,
actualiza el comparativo local y abre la misma página. El comparativo agrupa
los enlaces de película por título saneado y año, y muestra la cobertura de
IMDb y TMDb y los resultados de los cotejos guardados. El historial conserva
los cortes con cambios y muestra los recuentos históricos de fichas con su
criterio original.

## El catálogo viene incluido

La descarga incluye los datos necesarios para consultar las películas en ambas
versiones, con Jellyfin y las marcas de **Lo tengo**. Conserva la carpeta completa
para que las páginas encuentren el catálogo y sus imágenes de presentación.

La base SQLite original y los tokens de acceso permanecen fuera del repositorio.

## Para quienes mantienen el proyecto

La información técnica está en la [guía de arquitectura](docs/ARCHITECTURE.md),
la [guía de datos compartidos](docs/GUI_CATALOG.md) y la
[documentación del actualizador](tools/java/catalog-classifier/README.md).
