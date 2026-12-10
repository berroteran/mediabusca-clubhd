# Backlog de Catalogo Club-HD

Los códigos `MB-001`, `MB-002` y siguientes forman una secuencia única para todos los tipos. Cada código se conserva aunque cambien el título, el tipo o la prioridad, y nunca se reutiliza.

**Tipos** · `Feature` para capacidades nuevas o mejoras, `Bug` para defectos y `Seguridad` para riesgos o controles de seguridad.

La prioridad, el impacto y la dificultad son estimaciones iniciales. Las dependencias indican el orden necesario para entregar una funcionalidad.

| Código | Título | Tipo |
| --- | --- | --- |
| [MB-001](#mb-001) | Dónde ver una película | Feature |
| [MB-002](#mb-002) | Detección y selección de país | Feature |

## MB-001

### Dónde ver una película

| Campo | Detalle |
| --- | --- |
| Tipo | Feature |
| Prioridad | Media. Es una mejora prevista para más adelante. |
| Impacto | Medio. Permite descubrir desde la ficha las opciones de streaming del país seleccionado. |
| Dificultad | Media, sujeta al proveedor. Hay que integrar su API y resolver el acceso desde la descarga compartida. |
| Alcance | Fichas de películas de V1 y V2. JavaScript en el navegador desde `file://`, catálogo estático y consulta bajo demanda con conexión a Internet. |
| Dependencia | Depende de [MB-002](#mb-002). El país que entrega esa tarea determina qué ofertas regionales se deben mostrar. |

**Descripción**

Al abrir la ficha, consultar la disponibilidad por ID de película y país, y mostrar los servicios y enlaces que devuelva el proveedor. La integración con el proveedor irá en un archivo JavaScript separado que entregue un formato común a ambas interfaces, para que se pueda sustituir sin cambiar la ficha. Queda por definir el proveedor y cómo acceder a su API desde el ZIP público sin incorporar una clave privada.

**Historia de usuario**

Como persona que consulta una ficha, quiero ver dónde está disponible la película en el país seleccionado para saber qué servicio puedo usar para verla.

## MB-002

### Detección y selección de país

| Campo | Detalle |
| --- | --- |
| Tipo | Feature |
| Prioridad | Media. Se entrega antes de MB-001 porque le proporciona el país. |
| Impacto | Alto dentro de «Dónde ver». El país determina la validez regional de los resultados. |
| Dificultad | Baja. Requiere estimar el país, ofrecer un selector manual y contemplar que la detección no esté disponible. |
| Alcance | País de consulta para V1 y V2. Detección inicial por IP pública con conexión a Internet y selección manual. |
| Dependencia | Habilita [MB-001](#mb-001) al proporcionar el código de país para la consulta. Puede desarrollarse y probarse por separado. |

**Descripción**

Estimar el país de la conexión por IP pública al abrir Catalogo Club-HD y usarlo como valor inicial. Permitir que el usuario seleccione otro país y que su elección tenga prioridad. Mantener disponible el selector si falla la detección automática.

**Historia de usuario**

Como persona que busca dónde ver una película, quiero que Catalogo Club-HD sugiera el país de mi conexión y me permita corregirlo para ver las plataformas disponibles en el país que me interesa.
