from PIL import Image
shots = [Image.open(f'shot{i}.png').convert('RGB') for i in range(1, 5)]
shots = [s.resize((s.width * 800 // s.height, 800)) for s in shots]
out = Image.new('RGB', (sum(s.width for s in shots) + 24, 800), 'white')
x = 0
for s in shots:
    out.paste(s, (x, 0))
    x += s.width + 8
out.save('all.jpg', quality=70)
