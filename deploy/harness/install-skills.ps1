# Installs the skills listed in skills.txt into the running harness and writes its user-global AGENTS.md.
#   .\deploy\harness\install-skills.ps1                    # DOCKER_HOST/DOCKER_CONFIG already pointing at the phone
# Skills land in $DSH_HOME/skills (/root/.dsh/skills) and are picked up without a restart.
# AGENTS.md = AGENTS.header.md + the full ponytail and i-have-adhd rules, so they apply to every reply
# (i-have-adhd is model-hidden as a skill: disable-model-invocation: true). New chats read it.
# Requires git on the PC. Repositories are cloned fresh (latest commit) on every run.
param([string] $Docker = "docker", [string] $Container = "harness")
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot
$work = Join-Path ([IO.Path]::GetTempPath()) "pv-skills-$PID"
$stage = Join-Path $work "stage\skills"
New-Item -ItemType Directory -Force $stage | Out-Null
function Invoke-Docker { & $Docker @args; if ($LASTEXITCODE -ne 0) { throw "docker $($args -join ' ') failed" } }

try {
    $names = @()
    foreach ($line in Get-Content (Join-Path $here "skills.txt")) {
        if ($line -match '^\s*(#|$)') { continue }
        $repo, $path = -split $line
        $dir = Join-Path $work ("repos\" + ($repo -replace '/', '_'))
        git clone -q --depth 1 "https://github.com/$repo.git" $dir
        if ($LASTEXITCODE -ne 0) { throw "git clone $repo failed" }
        $sources = if ($path -eq ".") { @(Get-Item $dir) }
                   elseif ($path.EndsWith("/*")) { Get-ChildItem (Join-Path $dir $path.TrimEnd('*', '/')) -Directory | Where-Object { Test-Path (Join-Path $_.FullName "SKILL.md") } }
                   else { @(Get-Item (Join-Path $dir $path)) }
        foreach ($src in $sources) {
            $name = if ($path -eq ".") { $repo.Split('/')[1] } else { $src.Name }
            if (-not (Test-Path (Join-Path $src.FullName "SKILL.md"))) { throw "$repo/$path has no SKILL.md" }
            robocopy $src.FullName (Join-Path $stage $name) /E /XD .git /NFL /NDL /NJH /NJS /NP | Out-Null
            if ($LASTEXITCODE -ge 8) { throw "copy of $name failed" }
            $names += $name
        }
    }

    # Always-on rules: header + both skill bodies without their frontmatter.
    $body = { param($n) ([IO.File]::ReadAllText((Join-Path $stage "$n\SKILL.md")) -replace '(?s)^---\r?\n.*?\r?\n---\r?\n', '').Trim() }
    $agents = [IO.File]::ReadAllText((Join-Path $here "AGENTS.header.md")).Trim() +
        "`n`n---`n`n<!-- Source: github.com/DietrichGebert/ponytail (MIT) -->`n`n" + (& $body "ponytail") +
        "`n`n---`n`n<!-- Source: github.com/ayghri/i-have-adhd (MIT) -->`n`n" + (& $body "i-have-adhd") + "`n"
    [IO.File]::WriteAllText((Join-Path $work "AGENTS.md"), $agents, (New-Object Text.UTF8Encoding $false))

    # Replace only the skills we manage; others in /root/.dsh/skills stay.
    Invoke-Docker exec $Container sh -c ("mkdir -p /root/.dsh/skills && cd /root/.dsh/skills && rm -rf " + ($names -join ' '))
    Invoke-Docker cp "$stage\." "${Container}:/root/.dsh/skills"
    Invoke-Docker cp (Join-Path $work "AGENTS.md") "${Container}:/root/.dsh/AGENTS.md"
    if ($names -contains "impeccable") {
        Invoke-Docker cp (Join-Path $here "impeccable-engine.mjs") "${Container}:/tmp/impeccable-engine.mjs"
        Invoke-Docker exec $Container node /tmp/impeccable-engine.mjs /root/.dsh/skills/impeccable/scripts
    }
    Write-Host ("Installed {0} skills: {1}" -f $names.Count, ($names -join ', '))
} finally { Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue }
