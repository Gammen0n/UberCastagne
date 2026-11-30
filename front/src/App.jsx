import { Navigate, Route, Routes } from 'react-router-dom'
import { useAuth } from 'react-oidc-context'
import Button from '@mui/material/Button'
import LoginIcon from '@mui/icons-material/Login'
import Catalog from './pages/Catalog.jsx'

function Home() {
  const auth = useAuth()

  return (
    <main className="home">
      <Button
        color="inherit"
        onClick={() => void auth.signinRedirect()}
        size="large"
        startIcon={<LoginIcon />}
        variant="contained"
        sx={{
          bgcolor: '#ffffff',
          boxShadow: '0 8px 24px rgba(0, 0, 0, 0.25)',
          color: '#082f6b',
          fontWeight: 700,
          px: 3,
          py: 1.25,
          '&:hover': {
            bgcolor: '#e5e7eb',
          },
        }}
      >
        Connexion
      </Button>
    </main>
  )
}

export default function App() {
  const auth = useAuth()
  if (auth.error) return <main className="home">Erreur de connexion : {auth.error.message}</main>
  return (
    <Routes>
      <Route path="/" element={<Home />} />
      <Route path="/callback" element={auth.isAuthenticated ? <Navigate to="/fighters" replace /> : <main className="home">Connexion en cours…</main>} />
      <Route path="/catalog" element={<Catalog />} />
      <Route path="/fighters" element={auth.isLoading ? <main className="home">Chargement…</main> : auth.isAuthenticated ? <Catalog /> : <Navigate to="/" replace />} />
    </Routes>
  )
}
