//! Renderizador OpenGL ES 3.0 con fallback automático a OpenGL ES 2.0 en Rust.
//!
//! Lógica contenida aquí:
//! - Carga dinámicamente `libEGL.so` y `libGLESv2.so` mediante `libloading` + `khronos-egl`.
//! - Intenta crear un contexto **OpenGL ES 3.0** (`EGL_CONTEXT_CLIENT_VERSION = 3`).
//! - Si el dispositivo o driver no soporta ES 3.0 (o si el usuario activó la prueba de
//!   compatibilidad), realiza un **fallback transparente a OpenGL ES 2.0**.
//! - Compila shaders GLSL `#version 300 es` (en ES 3.0) o `#version 100` (en ES 2.0)
//!   con extensión `GL_TEXTURE_EXTERNAL_OES` para consumir frames de `ASurfaceTexture`
//!   y dibujarlos sobre el `ANativeWindow` de entrada de `AMediaCodec`.
//! - Aplica la matriz de transformación 4x4 de `SurfaceTexture` para respetar rotación
//!   y orientación de pantalla sin copias de memoria en CPU (pipeline zero-copy en GPU).

#![cfg(target_os = "android")]

use std::ffi::{CString, c_void};

use glow::HasContext;
use khronos_egl as egl;
use log::{info, warn};

use crate::config::{ActiveGlVersion, RecorderError, egl_attempt_order};

const GL_TEXTURE_EXTERNAL_OES: u32 = 0x8D65;
const EGL_OPENGL_ES3_BIT_KHR: egl::Int = 0x0040;
const EGL_RECORDABLE_ANDROID: egl::Int = 0x3142;

/// Shader de vértices para OpenGL ES 3.0.
const VERTEX_SHADER_ES3: &str = r#"#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
out vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"#;

/// Shader de fragmentos para OpenGL ES 3.0 con textura externa de Android.
const FRAGMENT_SHADER_ES3: &str = r#"#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vTexCoord;
uniform samplerExternalOES uTexture;
out vec4 fragColor;

void main() {
    fragColor = texture(uTexture, vTexCoord);
}
"#;

/// Shader de vértices fallback para OpenGL ES 2.0.
const VERTEX_SHADER_ES2: &str = r#"#version 100
attribute vec2 aPosition;
attribute vec2 aTexCoord;
uniform mat4 uTexMatrix;
varying vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"#;

/// Shader de fragmentos fallback para OpenGL ES 2.0.
const FRAGMENT_SHADER_ES2: &str = r#"#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTexCoord;
uniform samplerExternalOES uTexture;

void main() {
    gl_FragColor = texture2D(uTexture, vTexCoord);
}
"#;

/// Cuadrilátero fullscreen (x, y, u, v) en tiras de triángulos (TRIANGLE_STRIP).
#[rustfmt::skip]
const QUAD_VERTICES: [f32; 16] = [
    -1.0, -1.0,  0.0, 0.0,
     1.0, -1.0,  1.0, 0.0,
    -1.0,  1.0,  0.0, 1.0,
     1.0,  1.0,  1.0, 1.0,
];

type EglPresentationTimeFn =
    unsafe extern "C" fn(egl::EGLDisplay, egl::EGLSurface, i64) -> egl::Boolean;

/// Encapsula el ciclo de vida completo de EGL + OpenGL ES 3.0 / 2.0.
pub struct GlSurfaceRenderer {
    egl: egl::DynamicInstance<egl::EGL1_4>,
    _gles_lib: libloading::Library,
    display: egl::Display,
    context: egl::Context,
    surface: egl::Surface,
    gl: glow::Context,
    program: glow::Program,
    vbo: glow::Buffer,
    vao: Option<glow::VertexArray>,
    external_tex: glow::Texture,
    tex_matrix_loc: Option<glow::UniformLocation>,
    tex_sampler_loc: Option<glow::UniformLocation>,
    presentation_time_fn: Option<EglPresentationTimeFn>,
    pub active_version: ActiveGlVersion,
}

impl GlSurfaceRenderer {
    /// Inicializa EGL sobre el `ANativeWindow` del encoder intentando OpenGL ES 3.0
    /// y cayendo automáticamente a OpenGL ES 2.0 si es necesario.
    ///
    /// # Safety
    /// `native_window` debe ser un puntero válido `ANativeWindow*` vivo durante
    /// toda la vida del `GlSurfaceRenderer`.
    pub unsafe fn new(
        native_window: *mut ndk_sys::ANativeWindow,
        width: i32,
        height: i32,
        prefer_gles3: bool,
        force_es2_fallback: bool,
    ) -> Result<Self, RecorderError> {
        if native_window.is_null() {
            return Err(RecorderError::GraphicsInit(
                "ANativeWindow de entrada es nulo".into(),
            ));
        }

        let egl_lib = unsafe { libloading::Library::new("libEGL.so") }
            .map_err(|e| RecorderError::GraphicsInit(format!("No se pudo abrir libEGL.so: {e}")))?;
        let egl = unsafe { egl::DynamicInstance::<egl::EGL1_4>::load_required_from(egl_lib) }
            .map_err(|e| RecorderError::GraphicsInit(format!("Fallo cargando EGL 1.4: {e}")))?;

        let gles_lib = unsafe { libloading::Library::new("libGLESv2.so") }.map_err(|e| {
            RecorderError::GraphicsInit(format!("No se pudo abrir libGLESv2.so: {e}"))
        })?;

        let display = unsafe { egl.get_display(egl::DEFAULT_DISPLAY) }
            .ok_or_else(|| RecorderError::GraphicsInit("eglGetDisplay retornó None".into()))?;

        egl.initialize(display)
            .map_err(|e| RecorderError::GraphicsInit(format!("eglInitialize falló: {e}")))?;

        let attempts = egl_attempt_order(prefer_gles3, force_es2_fallback);
        let mut chosen: Option<(egl::Config, egl::Context, ActiveGlVersion)> = None;

        for &major in attempts {
            let renderable_bit = if major == 3 {
                EGL_OPENGL_ES3_BIT_KHR
            } else {
                egl::OPENGL_ES2_BIT
            };

            let config_attribs = [
                egl::RED_SIZE,
                8,
                egl::GREEN_SIZE,
                8,
                egl::BLUE_SIZE,
                8,
                egl::ALPHA_SIZE,
                8,
                egl::RENDERABLE_TYPE,
                renderable_bit,
                EGL_RECORDABLE_ANDROID,
                1,
                egl::NONE,
            ];

            let Ok(Some(config)) = egl.choose_first_config(display, &config_attribs) else {
                warn!("EGL config no disponible para OpenGL ES {major}.0, probando fallback...");
                continue;
            };

            let ctx_attribs = [egl::CONTEXT_CLIENT_VERSION, major, egl::NONE];
            match egl.create_context(display, config, None, &ctx_attribs) {
                Ok(ctx) => {
                    let version = if major == 3 {
                        ActiveGlVersion::Es30
                    } else {
                        ActiveGlVersion::Es20Fallback
                    };
                    info!("Contexto gráfico inicializado: {}", version.label());
                    chosen = Some((config, ctx, version));
                    break;
                }
                Err(err) => {
                    warn!("No se pudo crear contexto OpenGL ES {major}.0 ({err}), intentando siguiente nivel...");
                }
            }
        }

        let (config, context, active_version) = chosen.ok_or_else(|| {
            RecorderError::GraphicsInit(
                "Ni OpenGL ES 3.0 ni OpenGL ES 2.0 pudieron inicializarse en este dispositivo".into(),
            )
        })?;

        let surface = unsafe {
            egl.create_window_surface(display, config, native_window as egl::NativeWindowType, None)
        }
        .map_err(|e| RecorderError::GraphicsInit(format!("eglCreateWindowSurface falló: {e}")))?;

        egl.make_current(display, Some(surface), Some(surface), Some(context))
            .map_err(|e| RecorderError::GraphicsInit(format!("eglMakeCurrent falló: {e}")))?;

        // Cargador híbrido: consulta eglGetProcAddress y hace fallback a símbolos en libGLESv2.so
        let gl = unsafe {
            glow::Context::from_loader_function(|symbol| {
                if let Some(addr) = egl.get_proc_address(symbol) {
                    return addr as *const c_void;
                }
                if let Ok(c_sym) = CString::new(symbol)
                    && let Ok(sym) = gles_lib.get::<*const c_void>(c_sym.as_bytes_with_nul())
                {
                    return *sym;
                }
                std::ptr::null()
            })
        };

        // Intentar resolver extensión opcional para timestamps exactos de presentación en MediaCodec
        let presentation_time_fn: Option<EglPresentationTimeFn> = egl
            .get_proc_address("eglPresentationTimeANDROID")
            .map(|ptr| unsafe { std::mem::transmute(ptr) });

        let (vs_src, fs_src) = match active_version {
            ActiveGlVersion::Es30 => (VERTEX_SHADER_ES3, FRAGMENT_SHADER_ES3),
            ActiveGlVersion::Es20Fallback => (VERTEX_SHADER_ES2, FRAGMENT_SHADER_ES2),
        };

        let program = unsafe { compile_program(&gl, vs_src, fs_src)? };

        let vbo = unsafe { gl.create_buffer() }
            .map_err(|e| RecorderError::GraphicsInit(format!("create_buffer: {e}")))?;
        unsafe {
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(vbo));
            let bytes = std::slice::from_raw_parts(
                QUAD_VERTICES.as_ptr() as *const u8,
                std::mem::size_of_val(&QUAD_VERTICES),
            );
            gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, bytes, glow::STATIC_DRAW);
        }

        // VAO solo existe en el core de OpenGL ES 3.0; en ES 2.0 vinculamos atributos directo al dibujar
        let vao = if active_version == ActiveGlVersion::Es30 {
            let va = unsafe { gl.create_vertex_array() }
                .map_err(|e| RecorderError::GraphicsInit(format!("create_vertex_array: {e}")))?;
            unsafe {
                gl.bind_vertex_array(Some(va));
                configure_vertex_attribs(&gl, program);
                gl.bind_vertex_array(None);
            }
            Some(va)
        } else {
            None
        };

        let external_tex = unsafe { gl.create_texture() }
            .map_err(|e| RecorderError::GraphicsInit(format!("create_texture: {e}")))?;
        unsafe {
            gl.bind_texture(GL_TEXTURE_EXTERNAL_OES, Some(external_tex));
            gl.tex_parameter_i32(
                GL_TEXTURE_EXTERNAL_OES,
                glow::TEXTURE_MIN_FILTER,
                glow::LINEAR as i32,
            );
            gl.tex_parameter_i32(
                GL_TEXTURE_EXTERNAL_OES,
                glow::TEXTURE_MAG_FILTER,
                glow::LINEAR as i32,
            );
            gl.tex_parameter_i32(
                GL_TEXTURE_EXTERNAL_OES,
                glow::TEXTURE_WRAP_S,
                glow::CLAMP_TO_EDGE as i32,
            );
            gl.tex_parameter_i32(
                GL_TEXTURE_EXTERNAL_OES,
                glow::TEXTURE_WRAP_T,
                glow::CLAMP_TO_EDGE as i32,
            );
            gl.viewport(0, 0, width, height);
        }

        let tex_matrix_loc = unsafe { gl.get_uniform_location(program, "uTexMatrix") };
        let tex_sampler_loc = unsafe { gl.get_uniform_location(program, "uTexture") };

        Ok(Self {
            egl,
            _gles_lib: gles_lib,
            display,
            context,
            surface,
            gl,
            program,
            vbo,
            vao,
            external_tex,
            tex_matrix_loc,
            tex_sampler_loc,
            presentation_time_fn,
            active_version,
        })
    }

    /// Devuelve el ID crudo OpenGL de la textura externa para asociarla con `ASurfaceTexture`.
    pub fn external_texture_id(&self) -> u32 {
        self.external_tex.0.get()
    }

    /// Dibuja el frame actual de `ASurfaceTexture` en el surface de `AMediaCodec` y realiza `eglSwapBuffers`.
    pub fn draw_frame(&self, tex_matrix: &[f32; 16], pts_ns: i64) -> Result<(), RecorderError> {
        unsafe {
            self.gl.clear_color(0.0, 0.0, 0.0, 1.0);
            self.gl.clear(glow::COLOR_BUFFER_BIT);

            self.gl.use_program(Some(self.program));
            self.gl.active_texture(glow::TEXTURE0);
            self.gl
                .bind_texture(GL_TEXTURE_EXTERNAL_OES, Some(self.external_tex));

            if let Some(ref loc) = self.tex_sampler_loc {
                self.gl.uniform_1_i32(Some(loc), 0);
            }
            if let Some(ref loc) = self.tex_matrix_loc {
                self.gl.uniform_matrix_4_f32_slice(Some(loc), false, tex_matrix);
            }

            if let Some(vao) = self.vao {
                self.gl.bind_vertex_array(Some(vao));
            } else {
                self.gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.vbo));
                configure_vertex_attribs(&self.gl, self.program);
            }

            self.gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);

            if self.vao.is_some() {
                self.gl.bind_vertex_array(None);
            }
        }

        if let Some(set_pts) = self.presentation_time_fn {
            unsafe {
                set_pts(self.display.as_ptr(), self.surface.as_ptr(), pts_ns);
            }
        }

        self.egl
            .swap_buffers(self.display, self.surface)
            .map_err(|e| RecorderError::GraphicsInit(format!("eglSwapBuffers: {e}")))
    }
}

impl Drop for GlSurfaceRenderer {
    fn drop(&mut self) {
        unsafe {
            let _ = self.egl.make_current(self.display, None, None, None);
            self.gl.delete_texture(self.external_tex);
            if let Some(vao) = self.vao {
                self.gl.delete_vertex_array(vao);
            }
            self.gl.delete_buffer(self.vbo);
            self.gl.delete_program(self.program);
            let _ = self.egl.destroy_surface(self.display, self.surface);
            let _ = self.egl.destroy_context(self.display, self.context);
            let _ = self.egl.terminate(self.display);
        }
    }
}

unsafe fn configure_vertex_attribs(gl: &glow::Context, program: glow::Program) {
    let stride = (4 * std::mem::size_of::<f32>()) as i32;
    if let Some(pos_loc) = unsafe { gl.get_attrib_location(program, "aPosition") } {
        unsafe {
            gl.enable_vertex_attrib_array(pos_loc);
            gl.vertex_attrib_pointer_f32(pos_loc, 2, glow::FLOAT, false, stride, 0);
        }
    }
    if let Some(uv_loc) = unsafe { gl.get_attrib_location(program, "aTexCoord") } {
        unsafe {
            gl.enable_vertex_attrib_array(uv_loc);
            gl.vertex_attrib_pointer_f32(
                uv_loc,
                2,
                glow::FLOAT,
                false,
                stride,
                (2 * std::mem::size_of::<f32>()) as i32,
            );
        }
    }
}

unsafe fn compile_program(
    gl: &glow::Context,
    vs_src: &str,
    fs_src: &str,
) -> Result<glow::Program, RecorderError> {
    let vs = unsafe { compile_shader(gl, glow::VERTEX_SHADER, vs_src)? };
    let fs = unsafe { compile_shader(gl, glow::FRAGMENT_SHADER, fs_src)? };

    let program = unsafe { gl.create_program() }
        .map_err(|e| RecorderError::GraphicsInit(format!("create_program: {e}")))?;

    unsafe {
        gl.attach_shader(program, vs);
        gl.attach_shader(program, fs);
        gl.link_program(program);
        let linked = gl.get_program_link_status(program);
        gl.delete_shader(vs);
        gl.delete_shader(fs);
        if !linked {
            let log = gl.get_program_info_log(program);
            gl.delete_program(program);
            return Err(RecorderError::GraphicsInit(format!(
                "Error enlazando programa GLSL: {log}"
            )));
        }
    }

    Ok(program)
}

unsafe fn compile_shader(
    gl: &glow::Context,
    shader_type: u32,
    src: &str,
) -> Result<glow::Shader, RecorderError> {
    let shader = unsafe { gl.create_shader(shader_type) }
        .map_err(|e| RecorderError::GraphicsInit(format!("create_shader: {e}")))?;

    unsafe {
        gl.shader_source(shader, src);
        gl.compile_shader(shader);
        if !gl.get_shader_compile_status(shader) {
            let log = gl.get_shader_info_log(shader);
            gl.delete_shader(shader);
            return Err(RecorderError::GraphicsInit(format!(
                "Error compilando shader GLSL: {log}"
            )));
        }
    }

    Ok(shader)
}
