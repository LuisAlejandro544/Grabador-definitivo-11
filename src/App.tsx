/**
 * @license
 * SPDX-License-Identifier: Apache-2.0
 */

/**
 * Componente raíz mínimo solicitado para mantener activo el entorno web
 * mientras el proyecto principal móvil reside en /android y /rust.
 */
export default function App() {
  return (
    <main className="min-h-screen flex items-center justify-center bg-slate-950 text-slate-100">
      <h1 className="text-3xl font-semibold tracking-tight">Hello World</h1>
    </main>
  );
}
