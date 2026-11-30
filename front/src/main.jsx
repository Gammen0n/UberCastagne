import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router-dom'
import App from './App.jsx'
import { AuthProvider } from 'react-oidc-context'
import './styles.css'
import '@fontsource/inter/400.css'
import '@fontsource/inter/500.css'
import '@fontsource/inter/600.css'
import '@fontsource/barlow-condensed/600.css'
import '@fontsource/barlow-condensed/700.css'
import './styles/tokens.css'
import './styles/base.css'
import './styles/components.css'

const authority = import.meta.env.VITE_ZITADEL_AUTHORITY
const clientId = import.meta.env.VITE_ZITADEL_CLIENT_ID

createRoot(document.getElementById('root')).render(
  <StrictMode>
    <BrowserRouter>
      {authority && clientId ? (
        <AuthProvider
          authority={authority}
          client_id={clientId}
          redirect_uri={`${window.location.origin}/callback`}
          post_logout_redirect_uri={window.location.origin}
          response_type="code"
          scope="openid profile email"
          onSigninCallback={() => window.history.replaceState({}, document.title, '/callback')}
        >
          <App />
        </AuthProvider>
      ) : (
        <main className="home">Configurez Zitadel dans front/.env pour activer la connexion.</main>
      )}
    </BrowserRouter>
  </StrictMode>,
)
