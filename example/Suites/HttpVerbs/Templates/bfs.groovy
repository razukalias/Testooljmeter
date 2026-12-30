def value = Runtime.Get("bfs")?.toString() ?: ''
return value.startsWith('Ä20') ? value[3..-1] : value
