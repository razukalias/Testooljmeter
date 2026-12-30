def env = (Runtime.Get("environment")?.toString() ?: '').trim().toUpperCase(Locale.ROOT)
def h = (Runtime.Get("h")?.toString() ?: '').trim().toLowerCase(Locale.ROOT)

def users = [
    h1: [U: 'daag02', T: 'jobi01', PT: 'elfa03'],
    h2: [U: 'jobi01', T: 'tstt02rael02', PT: 'Tstt02kaes01']
]

return users[h]?.get(env) ?: ''
