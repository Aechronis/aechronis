# Writing for the wiki

## Writing your page

Go to your page on the website and hit "Edit page" at the bottom, which takes you to GitHub. Replace *Coming soon* with whatever you've written. There's a "Preview" tab if you want to check how it looks. When you're happy, click "Commit changes", then "Propose changes", then "Create pull request".

And you're done. We'll give it a read, and it goes up on the site once we merge it.

New to Markdown? This [Markdown guide](https://www.markdownguide.org/basic-syntax/) covers pretty much everything you'll need.

## Pictures

Get your text in first. After that, head to your fork on GitHub and switch to the branch you just made (usually `patch-1`). Open `site/src/public/wiki`, click "Add file" > "Upload files", and commit to that same branch.

Then drop this into your page wherever you want the picture:

```markdown
![Town hall](/wiki/town-hall.png)
```

Stick to lowercase file names with no spaces, and try to keep pictures under 500 KB. Your pull request picks up the changes by itself.

## Videos

Please don't upload videos to GitHub. Send yours to DCFiendish in a Discord DM and he'll put it on the Aechronis YouTube channel, then send you the link. Paste this into your page and swap `VIDEO_ID` for the bit after `v=` in that link:

```html
<iframe width="100%" style="aspect-ratio: 16/9" src="https://www.youtube.com/embed/VIDEO_ID" title="Video" allowfullscreen></iframe>
```

## Before you send it

- Put commands in backticks (that's the key above Tab). So if you type `` `/msg <player>` `` it shows up as `/msg <player>`.
- One page per pull request makes our lives easier. If you think we're missing a page, just ask.
- Don't worry about `weapons.md` or `vehicles.md` in the `iterations` folders, and please leave them as they are.
