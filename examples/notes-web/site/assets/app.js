// Plain JavaScript, no build step. Text from the API is only ever set with textContent.
const list = document.getElementById('notes')
const status = document.getElementById('status')
const served = document.getElementById('served')

async function load() {
  try {
    const response = await fetch('/api/notes', { headers: { Accept: 'application/json' } })
    if (!response.ok) throw new Error(`the API answered ${response.status}`)
    const body = await response.json()
    list.replaceChildren(
      ...body.notes.map((note) => {
        const item = document.createElement('li')
        const text = document.createElement('span')
        text.textContent = note.text
        const by = document.createElement('small')
        by.textContent = ` written by ${note.writtenBy}`
        item.append(text, by)
        return item
      }),
    )
    served.textContent = `API served by ${body.servedBy}`
    status.textContent = body.notes.length === 0 ? 'No notes yet.' : ''
  } catch (error) {
    status.textContent = `Could not load the notes: ${error.message}`
  }
}

document.getElementById('add').addEventListener('submit', async (event) => {
  event.preventDefault()
  const input = document.getElementById('text')
  const response = await fetch('/api/notes', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ text: input.value }),
  })
  if (response.ok) {
    input.value = ''
    await load()
  } else {
    status.textContent = `Could not add the note: the API answered ${response.status}`
  }
})

load()
