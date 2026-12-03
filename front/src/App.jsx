import { Navigate, Route, Routes, useNavigate } from 'react-router-dom'
import { useAuth } from 'react-oidc-context'
import Button from '@mui/material/Button'
import LoginIcon from '@mui/icons-material/Login'
import AppShell from './components/AppShell.jsx'
import Logo from './components/Logo.jsx'
import Fighters from './pages/Fighters.jsx'
import Venues from './pages/Venues.jsx'
import FighterProfile from './pages/FighterProfile.jsx'
import VenueSlots from './pages/VenueSlots.jsx'
import Orders from './pages/Orders.jsx'
import OrderTracking from './pages/OrderTracking.jsx'
import NewOrder from './pages/NewOrder.jsx'
import FighterBookings from './pages/FighterBookings.jsx'

function Home() {
  const auth = useAuth()

  return (
    <main className="home">
      <Logo variant="compact" tone="light" />
      <Button
        color="inherit"
        onClick={() => void auth.signinRedirect()}
        size="large"
        startIcon={<LoginIcon />}
        variant="contained"
        disableElevation
        sx={{
          bgcolor: 'var(--accent)',
          color: 'var(--text-on-dark)',
          borderRadius: 'var(--radius-button)',
          fontFamily: 'var(--font-body)',
          fontWeight: 'var(--weight-semibold)',
          textTransform: 'none',
          px: 'var(--space-6)',
          py: 'var(--space-3)',
          transition: 'background-color var(--duration-fast) var(--ease-out)',
          '&:hover': { bgcolor: 'var(--accent-hover)' },
          '&:focus-visible': {
            outline: 'var(--ring-width) solid var(--accent)',
            outlineOffset: 'var(--ring-offset)',
          },
        }}
      >
        Log in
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
<Route
  path="/callback"
  element={
    auth.isAuthenticated
      ? <Navigate to="/fighters" replace />
      : <main className="home">Connexion en cours…</main>
  }
/>

<Route
  element={
    auth.isLoading
      ? <main className="home">Chargement…</main>
      : auth.isAuthenticated
        ? <AppShell />
        : <Navigate to="/" replace />
  }
>
  <Route path="/fighters" element={<Fighters />} />
  <Route path="/fighters/:id" element={<FighterProfile />} />
  <Route path="/venues" element={<Venues />} />
  <Route path="/venues/:id" element={<VenueSlots />} />
  <Route path="/orders" element={<Orders />} />
  <Route path="/orders/new" element={<NewOrder />} />
  <Route path="/fighter-bookings" element={<FighterBookings />} />
  <Route path="/orders/:id" element={<OrderTracking />} />
</Route>

<Route path="/index" element={<Navigate to="/fighters" replace />} />
<Route path="/catalog" element={<Navigate to="/fighters" replace />} />
<Route path="*" element={<Navigate to="/fighters" replace />} />
    </Routes>
  )
}
