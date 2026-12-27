# Known limits of 2.0

What 2.0 can still get wrong: what the player does, what they see, what helps. Faults of ordinary play (one or two PCs: upgrade, play,
sync, recalculate) were fixed before the release. What is here takes several unusual steps, puts itself right at the next sync or login, or
can't be told from the data. Most of it gets fixed after the release. "Recalculate" is "Compare with 1.x…", then Apply.

**A missing trade.** Open the Grand Exchange's History tab in RuneLite soon after (it only shows your latest offers) and add it from there.

**A new or second PC.** Don't copy 1.x files over. Let your first PC sync, then sign in to osrs.cloud on the other one, and your history
comes along. With a copied file the PCs can show different profits for good, or different units of an order that ran when it was copied.

## Orders and units

- **The same offer twice in a row on mobile.** If an offer finishes and you place exactly the same one again (same item, price and
  quantity) on mobile, before RuneLite has seen the account in between, the plugin can take the two for one order. The units of one of them
  are then missing. RuneLite only sees the offers in your slots at the moment you log in, so it can't tell the two apart. Add the missing
  one from the History tab.
- **Cancelled and placed again exactly the same**, on mobile or in 1.x, with nothing bought in between: one order is shown in place of two.
  The units are right in most cases.
- **An offer that starts and finishes while no RuneLite is open**, and is collected before the next login: 2.0 doesn't know it. Add it from
  the History tab.
- **Two offers just alike, one after the other, on two PCs**, and the second one was placed while neither PC saw the slot: one record can
  cover both, so units count twice or are missing, and nothing asks.
- **An offer, then another one in the same slot that gets nothing, then the first one again exactly the same**, with two PCs: the last one
  can be taken for the first, and its units are wrong. Add or delete the order by hand.
- **The computer's clock jumps** by minutes or hours while an offer is open: units can count twice or be missing. Keep the clock on
  automatic. If another PC's clock is more than a month behind, units of an order that both PCs recorded can be missing.
- **A PC whose clock is behind**: a trade you delete or bring back there can change back when the other PC syncs. Correct the clock first.
- **An offer that was running when you upgraded two PCs**, and both have it in their 1.x file: its first units count twice until it ends.
  "To review" then asks whether it was one order or two. In some cases 2.0 doesn't ask, and the units stay double: it ended while neither PC
  saw it (on mobile), it was finished but not collected at the next login, one of the files is older than that offer or has its end already,
  or three PCs had it (only two are asked about). Delete the extra order.
  With several such offers just alike, a few units can also be missing or count twice without a question.
  Rarely, when one of the 1.x files is old and the same offer was placed again since, "one order" takes away units of the older one too.
- **An offer placed on one PC, nothing filled yet**, that finishes while no RuneLite is open and is collected on another PC: 2.0 doesn't
  record it, and nothing asks. Add it from the History tab.
- **Both PCs played, and the second one logs in before the first one's trades are on osrs.cloud**, or before it has them all (it waits 15
  seconds; a new PC with a large history can need longer): the order can count twice, or some of its units go to the order before it or are
  missing. Let the first PC sync before you log in on the other, and on a new PC, wait until your history is in before you
  collect offers. Delete an extra order; add a missing one from the History tab.
- **Two RuneLites open on one PC, and a second PC** that played the same order: when the second PC's trades reach osrs.cloud only after you
  logged in on the first, the order can very rarely count twice, or some of its units are missing on the second PC and on osrs.cloud.
  Nothing asks. Let the second PC sync before you log in on the first. Delete an extra order.
- **The Grand Exchange loads slowly at a login** (its slots look empty at first), while another PC is offline or hasn't sent its trades yet:
  an order can count twice, also after recalculating. "To review" often asks about it; if it doesn't, delete the extra order.
- **RuneLite closed within seconds of a login while an offer runs**, that offer finishes on your other PC, and you recalculate right at the
  next start: the order can count twice, and nothing asks. Seen only in simulated play. Delete the extra order.
- **RuneLite closed twice in a row before osrs.cloud answered**, and 1.x used on the same order after that: units can count twice.
- **An order both PCs recorded is deleted on one while it runs**: it can go on as an order of its own on the other. Delete it there too.
- **RuneLite is killed in the very moment it saves an order**: that order can show twice. Delete one of the two.
- **The same offer again in 1.x after the upgrade.** An offer ends in 2.0, you place exactly the same one in 1.x, and it finishes while
  RuneLite is closed: 2.0 takes it for its own first one, and the whole second order is missing. Add it from the History tab.
- **1.x used after the upgrade.** The last units of an order can be missing when you switch within seconds; they come at the next start. A
  1.x file that was deleted while an order was open, or that another program holds, can leave out the last units of that order.

## Sync

- **A trade that osrs.cloud refuses ten times** (about 4 hours) isn't sent any more. It counts on the PC and is missing on the site.
  Recalculating should send it again (not tested).
- **1.x kept only an order's average price**, without fractions: profit on trades from 1.x can be off by up to 1 gp per item. In rare cases
  osrs.cloud refuses the last units of an order that ran at the upgrade.
- **The status says that repairs stopped** after everything was put right: restart RuneLite.
- **A trade left out or brought back on the website, or on a PC without the 1.x file** ("The 2.0 way"): the website can show the old profit
  until a PC plays the account. A trade excluded on the site isn't listed on the plugin's item page; include it again on the site.
- **Recalculating while osrs.cloud can't be reached, or in the middle of a sync**, can show wrong figures until the next sync. Sync first,
  then recalculate.
- **A trade deleted offline, the account recalculated, and the trade brought back**, all before the next sync: osrs.cloud can show less
  than the PCs. Sync first here too.
- **A backup put back after a month's file was damaged**: what you changed in that month since the backup can be missing on this PC.
- **Old stock you had marked as still there**, sold, and unticked on the same PC before the sale has synced: the sale shows without a
  purchase. Unticking after the sync is fine.

## Answers in "To review"

- **An answer given while the order still sells** covers what was sold so far. When the order ends, the rest is asked about: answer again.
- **The same sale answered with a price on both PCs** before they sync: the items stay in stock although they were sold. Undo one of the two
  under "Your answers".
- **A purchase deleted, its sale answered with a cost, and the purchase brought back**: it stays in stock. Undo the answer.

## Recipes

- **"Take apart" can need two presses** when the recipe was made in 1.x and said in 2.0 too, or when two PCs were upgraded with it.
- **A flip that made two or more items, and another answer about only some of them**: the others use the parts of all, so their profit is
  too low. Give the answer for all of them, or take the recipe apart.
- **A recipe whose purchase was closed as old stock at the upgrade** has no effect in "As 1.x showed it" and "Start at zero".
- **A recipe flip that 1.x has lost** (removed there after the upgrade, or in an older file): it goes when the account is recalculated, with
  its profit. The trades stay, and nothing counts twice.
- **Both PCs made a recipe of the same units in 1.x**: one of the two counts.
- **Items written off on one PC, and used in a recipe on the other before the two synced**: the stock is wrong. Undo one of the two.

## Upgrade

- **"As 1.x showed it", and an offer that was running when you upgraded**: what it had bought by then is closed as old stock, so fewer
  units are held than you have, and their sale shows without a purchase. After "one order" in "To review" the number held can change once.
  Tick them under "Which of these do you still have?" ("Compare with 1.x…").
- **"Start at zero"**: a purchase from before the upgrade that is deleted and brought back shows its old profit until the account is
  recalculated. With an order removed in 1.x between the upgrade and the first sync, old stock can come back.
- **The second PC was upgraded "The 2.0 way", the first one wasn't, and the second PC's 1.x file is gone**: older sales that only that file
  had count nowhere.
- **A trade brought back in 2.0 that isn't in the 1.x file any more**, and the account counted another way and back: its 1.x profit can be
  missing.
- **Very large histories.** The list "Which of these do you still have?" opens in 25 to 33 seconds with 125,000 trades. The first
  start after an update that recalculates took 22 seconds with 179,000 orders. Recalculating 125,000 orders took 44 to 50 seconds, and
  the plugin's lists stood still for about 8 of them.

## Two accounts with the same 1.x trades (a copied file)

- **RuneLite doesn't know the original's name, it still waits for its login, and the copy was played on**: the copy's account gets the
  shared trades on osrs.cloud. Log in to the original character first. The same happens when the original's folder can't be opened, or it was
  deleted or switched off before the two were compared.
- **One switched off while offline, then the other one instead**: the first answer still counts, and the shared trades aren't sent. Go back
  to the first answer. With three accounts and several switches, delete the copies.
- **An account deleted while osrs.cloud has some of the shared trades as its own**: the other account sends all of them again, and
  osrs.cloud refuses those. Nothing is lost.
- **"Last bought" and "last sold"** can be missing on one of the two.

## The history of an old name

- **Added to different accounts on two PCs**: it counts in both there, and osrs.cloud keeps it under the first. Take it out of the wrong one.
- **Two PCs added it to the same account**: take it out on the PC that added it first. If that PC is gone, it can't be taken out.
- **A PC that hasn't heard yet that it was taken out**, and the right account logs in there: that PC counts the trades under both accounts
  until it has. If the right account is switched off there, switch it on.
- **A note edited on a PC that hasn't heard of it, or a trade deleted on the site before**: that trade stays with the wrong account. Delete
  it there.
- **A damaged file** can't be added, and a damaged kept copy can't be taken out: nothing changes, and 2.0 says so.
- **The file has more units of an order than osrs.cloud**: the website keeps the smaller number.
- **Two PCs give opposite answers about whose the trades are**: the answer that reaches osrs.cloud first counts.
- **A note written on a PC that was off while the history was taken out and added again** can be missing. Write it again.
- **Somebody else took over a name you gave up and played 1.x in the same profile**: 1.x saves both in one file, so their trades go to the
  old account until their first login with 2.0.
- **An account that logs in before you bring it back** starts anew, and "Bring back" says why it can't. The old history stays in the folder
  of deleted accounts.
- **A very large history** (180,000 trades) takes minutes to add, and fails with a sentence when RuneLite has too little memory.
