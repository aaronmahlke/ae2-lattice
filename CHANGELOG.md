## 1.1.0

Built for huge crafting jobs. **Update the server and all clients together** - the network format changed.

Measured on a job with 3,000 steps:

- Server work with a tree open: about 20x less (17.5 ms -> 0.84 ms per tick), and the gap grows with bigger jobs
- Network: updates are about 20x smaller, only what changed is sent
- Drawing: about 4x faster zoomed out, 6x faster at 100% zoom
- Less server work for running jobs even when nobody has a tree open
- Extremely large jobs that didn't fit into one network packet now load

Also:

- Long CPU names no longer run into the tree, absurdly large CPU numbers are shortened
- Lines into steps with lots of inputs stay between the columns
- Line labels are drawn on top of lines, icons no longer get darker when zoomed out
- Clicking a machine always highlights the machine shown on the card
- New client option `cachedRendering`: turn it off if icons or text look wrong with another rendering mod

## 1.0.0

First public release.

- Live crafting tree on AE2's Crafting Status screen (Tree / Grid toggle, remembered)
- Real machine status and progress for GregTech CEu, furnaces and AE2 molecular assemblers
- Subnet setups followed to the real machine; anvil names shown
- Machine panel with slots, tanks and the running recipe (EMI recipe box when available)
- Click a machine to highlight it in the world
- Correct handling of machines shared between steps and between CPUs
- Item animations, job-finished celebration and summary
- AE2-style CPU list and tooltips
