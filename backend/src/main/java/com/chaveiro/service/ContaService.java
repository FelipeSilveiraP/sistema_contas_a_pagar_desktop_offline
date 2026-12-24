package com.chaveiro.service;

import com.chaveiro.model.Conta;
import com.chaveiro.repository.ContaRepository;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Regras das contas a pagar, conforme o formulario Stitch "Inserir Conta"
 * e as regras do sistema legado (VBA). Filtro de duplicidade
 * "ultra-sensivel" restrito ao MES do vencimento (escopo da aba mensal
 * legado, aprovado pelo usuario).
 */
@Service
public class ContaService {

    private static final Logger log = LoggerFactory.getLogger(ContaService.class);

    /**
     * Mesma empresa com vencimento ate 3 dias de distancia = possivel duplicata. O VALOR nao
     * conta mais (pedido do usuario, 2026-11-25): boleto da mesma empresa, com o mesmo valor,
     * mas vencendo em outro dia (ex.: dia 12 e dia 29) e outro boleto, nao duplicata.
     */
    static final int JANELA_DIAS_DUPLICATA = 3;

    /**
     * Maior valor aceito (R$ 999.999.999,99). Sem teto, um valor absurdo estourava
     * a conversao para centavos (long) e virava "erro interno" 500.
     */
    public static final BigDecimal VALOR_MAXIMO = new BigDecimal("999999999.99");

    static final Set<String> FORMAS_PAGAMENTO =
            Set.of("boleto", "pix", "cartao", "transferencia", "dinheiro", "debito");
    static final Set<String> TIPOS_PESSOA = Set.of("PF", "PJ");

    private final ContaRepository repository;

    public ContaService(ContaRepository repository) {
        this.repository = repository;
    }

    public List<Conta> listar(String status) {
        try {
            return repository.listar(status);
        } catch (SQLException erro) {
            log.error("falha ao listar contas", erro);
            throw new IllegalStateException("falha ao consultar as contas", erro);
        }
    }

    public List<Conta> listarFixas() {
        try {
            return repository.listar(null, true);
        } catch (SQLException erro) {
            log.error("falha ao listar contas", erro);
            throw new IllegalStateException("falha ao consultar as contas", erro);
        }
    }

    public Conta buscarPorId(long id) {
        try {
            return repository.buscarPorId(id)
                    .orElseThrow(() -> new RecursoNaoEncontradoException("conta"));
        } catch (SQLException erro) {
            log.error("falha ao buscar conta id={}", id, erro);
            throw new IllegalStateException("falha ao consultar a conta", erro);
        }
    }

    public byte[] buscarAnexoPdf(long id) {
        try {
            return repository.buscarAnexoPdf(id)
                    .orElseThrow(() -> new RecursoNaoEncontradoException("anexo"));
        } catch (SQLException erro) {
            log.error("falha ao buscar anexo da conta id={}", id, erro);
            throw new IllegalStateException("falha ao consultar o anexo", erro);
        }
    }

    public Conta cadastrar(Conta dados, byte[] anexoPdf, boolean forcar) {
        Conta normalizado = comAnexo(normalizar(dados, null), anexoPdf);
        if (anexoPdf == null && !normalizado.semNotaFiscal()) {
            // regra do usuario: toda conta nova tem nota anexada OU a marca "sem nota"
            throw new DadosInvalidosException(Map.of("anexo",
                    "Anexe a nota fiscal ou marque \"Conta sem nota fiscal\"."));
        }
        validar(normalizado, anexoPdf);
        try {
            if (!forcar) {
                Conta duplicata = buscarPossivelDuplicata(normalizado);
                if (duplicata != null) {
                    // a conta igual veio de uma conta FIXA? o aviso diz "ja esta nas recorrentes"
                    ContaRepository.RecorrenteResumo recorrente = repository.recorrenteDaConta(duplicata.id()).orElse(null);
                    log.info("possivel duplicidade detectada: conta existente id={} recorrente id={}",
                            duplicata.id(), recorrente == null ? null : recorrente.id());
                    throw new PossivelDuplicataException(duplicata, recorrente);
                }
            }
            Conta criada = repository.inserir(normalizado, anexoPdf);
            return repository.buscarPorId(criada.id()).orElse(criada);
        } catch (SQLException erro) {
            log.error("falha ao cadastrar conta", erro);
            throw new IllegalStateException("falha ao salvar a conta", erro);
        }
    }

    public Conta atualizar(long id, Conta dados, byte[] anexoPdf) {
        Conta normalizado = comAnexo(normalizar(dados, id), anexoPdf);
        validar(normalizado, anexoPdf);
        try {
            if (!repository.atualizar(id, normalizado, anexoPdf)) {
                throw new RecursoNaoEncontradoException("conta");
            }
            return repository.buscarPorId(id).orElse(normalizado);
        } catch (SQLException erro) {
            log.error("falha ao atualizar conta id={}", id, erro);
            throw new IllegalStateException("falha ao atualizar a conta", erro);
        }
    }

    /** Exclui so a nota fiscal anexada; a conta passa a "Não anexada" e aceita outra nota. */
    public Conta removerAnexo(long id) {
        try {
            if (!repository.removerAnexo(id)) {
                throw new RecursoNaoEncontradoException("conta");
            }
            return repository.buscarPorId(id).orElseThrow(() -> new RecursoNaoEncontradoException("conta"));
        } catch (SQLException erro) {
            log.error("falha ao remover a nota fiscal da conta id={}", id, erro);
            throw new IllegalStateException("falha ao remover a nota fiscal", erro);
        }
    }

    public void excluir(long id) {
        try {
            if (!repository.excluir(id)) {
                throw new RecursoNaoEncontradoException("conta");
            }
        } catch (SQLException erro) {
            log.error("falha ao excluir conta id={}", id, erro);
            throw new IllegalStateException("falha ao excluir a conta", erro);
        }
    }

    Conta buscarPossivelDuplicata(Conta nova) {
        try {
            for (Conta existente : repository.listar(null)) {
                if (possivelDuplicata(existente, nova)) {
                    return existente;
                }
            }
            return null;
        } catch (SQLException erro) {
            log.error("falha ao verificar duplicidade", erro);
            throw new IllegalStateException("falha ao verificar duplicidade", erro);
        }
    }

    /**
     * Duplicata = a MESMA conta lancada duas vezes (regra de mercado de contas a pagar — SAP,
     * Oracle: fornecedor + valor/documento + data). Pedido do usuario, 2026-12-24: um boleto
     * de 15/2 da mesma empresa e mesmo valor de um de 15/1 era barrado; e outro mes, outra conta.
     * <p>So e possivel duplicata quando o VENCIMENTO esta a ate 3 dias E:
     * <ul>
     *   <li>mesma empresa (nome igual, sem acento/pontuacao/LTDA..., ou o mesmo cadastro) com o
     *       mesmo VALOR ou o mesmo NUMERO DO DOCUMENTO; ou</li>
     *   <li>mesmo numero do documento e mesmo valor (empresa digitada de outro jeito).</li>
     * </ul>
     * Nome so "parecido", dia do mes da conta fixa e valor parecido NAO contam mais.
     */
    static boolean possivelDuplicata(Conta existente, Conta nova) {
        if (existente.vencimento() == null || nova.vencimento() == null) {
            return false;
        }
        boolean perto = Math.abs(ChronoUnit.DAYS.between(existente.vencimento(), nova.vencimento())) <= JANELA_DIAS_DUPLICATA;
        if (!perto) {
            return false;
        }
        boolean mesmoValor = existente.valor() != null && nova.valor() != null && existente.valor().compareTo(nova.valor()) == 0;
        boolean mesmoDoc = mesmoDocumento(existente.numeroDocumento(), nova.numeroDocumento());
        return (mesmaEmpresa(existente, nova) && (mesmoValor || mesmoDoc)) || (mesmoDoc && mesmoValor);
    }

    private static boolean mesmoDocumento(String a, String b) {
        String da = a == null ? "" : a.replaceAll("[^0-9A-Za-z]", "");
        String db = b == null ? "" : b.replaceAll("[^0-9A-Za-z]", "");
        return !da.isEmpty() && da.equalsIgnoreCase(db);
    }

    /** Mesmo cadastro de empresa, ou o mesmo nome depois de padronizar ("Stam Ltda." = "STAM"). */
    static boolean mesmaEmpresa(Conta a, Conta b) {
        if (a.idEmpresa() != null && a.idEmpresa().equals(b.idEmpresa())) {
            return true;
        }
        String na = chaveEmpresa(a.nomeEmpresa());
        return !na.isEmpty() && na.equals(chaveEmpresa(b.nomeEmpresa()));
    }

    /** Nome da empresa padronizado: sem acento, pontuacao, espacos extras e LTDA/ME/EPP/EIRELI/SA. */
    static String chaveEmpresa(String nome) {
        String n = java.text.Normalizer.normalize(nome == null ? "" : nome, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]+", " ").trim();
        return n.replaceAll("(\\s(LTDA|ME|EPP|EIRELI|S\\s?A|CIA))+$", "").trim();
    }

    private static Conta normalizar(Conta dados, Long id) {
        return new Conta(
                id,
                dados.nomeEmpresa() == null ? "" : Texto.maiusculas(dados.nomeEmpresa()),
                dados.idEmpresa(),
                dados.razaoSocial(),
                dados.pagadorResponsavel() == null ? "" : Texto.maiusculas(dados.pagadorResponsavel()),
                dados.tipoPessoa() == null ? "PJ" : dados.tipoPessoa().trim().toUpperCase(),
                dados.formaPagamento() == null ? "" : dados.formaPagamento().trim().toLowerCase(),
                Texto.maiusculasOuNulo(dados.categoria()),
                Texto.maiusculasOuNulo(dados.numeroDocumento()),
                dados.valor(),
                dados.vencimento(),
                dados.boletoNaPasta(),
                dados.anexoNome() == null || dados.anexoNome().isBlank() ? null : dados.anexoNome().trim(),
                dados.semNotaFiscal(),
                dados.anexoRemovidoEm(),
                dados.status() == null ? "PENDENTE" : dados.status()
        );
    }

    /** Com arquivo: nome com a extensao do tipo REAL e "sem nota" desmarcado. */
    private static Conta comAnexo(Conta c, byte[] anexo) {
        if (anexo == null) {
            return c;
        }
        String nome = AnexoNotaFiscal.detectar(anexo)
                .map(tipo -> AnexoNotaFiscal.nomeComExtensao(c.anexoNome(), tipo))
                .orElse(c.anexoNome());
        return new Conta(c.id(), c.nomeEmpresa(), c.idEmpresa(), c.razaoSocial(), c.pagadorResponsavel(),
                c.tipoPessoa(), c.formaPagamento(), c.categoria(), c.numeroDocumento(), c.valor(),
                c.vencimento(), c.boletoNaPasta(), nome, false, null, c.status());
    }

    /** Tipo MIME do anexo pelo conteudo (para o download). */
    public static String tipoMimeAnexo(byte[] anexo) {
        return AnexoNotaFiscal.detectar(anexo).map(t -> t.mime).orElse("application/octet-stream");
    }

    private static void validar(Conta conta, byte[] anexoPdf) {
        Map<String, String> erros = new LinkedHashMap<>();

        if (conta.nomeEmpresa().length() < 2 || conta.nomeEmpresa().length() > 120) {
            erros.put("nomeEmpresa", "Informe o nome da empresa (de 2 a 120 caracteres).");
        }
        if (conta.pagadorResponsavel().isEmpty() || conta.pagadorResponsavel().length() > 120) {
            erros.put("pagadorResponsavel", "Informe o pagador responsável (de 1 a 120 caracteres).");
        }
        if (!TIPOS_PESSOA.contains(conta.tipoPessoa())) {
            erros.put("tipoPessoa", "Escolha o tipo de conta (pessoa física ou jurídica).");
        }
        if (!FORMAS_PAGAMENTO.contains(conta.formaPagamento())) {
            erros.put("formaPagamento", "Selecione o documento de cobrança.");
        }
        if (conta.valor() == null) {
            erros.put("valor", "Informe o valor da conta.");
        } else {
            if (conta.valor().signum() <= 0) {
                erros.put("valor", "O valor deve ser maior que zero.");
            } else if (conta.valor().stripTrailingZeros().scale() > 2) {
                erros.put("valor", "O valor deve ter no máximo 2 casas decimais.");
            } else if (conta.valor().compareTo(VALOR_MAXIMO) > 0) {
                erros.put("valor", "O valor deve ser de no máximo R$ 999.999.999,99.");
            }
        }
        if (conta.vencimento() == null) {
            erros.put("vencimento", "Informe a data de vencimento.");
        }
        if (conta.categoria() != null && conta.categoria().length() > 60) {
            erros.put("categoria", "A categoria deve ter até 60 caracteres.");
        }
        if (conta.numeroDocumento() != null && conta.numeroDocumento().length() > 60) {
            erros.put("numeroDocumento", "O número do documento deve ter até 60 caracteres.");
        }
        if (conta.anexoNome() != null && conta.anexoNome().length() > 200) {
            erros.put("anexoNome", "O nome do arquivo deve ter até 200 caracteres.");
        }
        if (anexoPdf != null) {
            AnexoNotaFiscal.validar(anexoPdf).ifPresent(msg -> erros.put("anexo", msg));
        }
        if (!"PENDENTE".equals(conta.status()) && !"PAGO".equals(conta.status())) {
            erros.put("status", "Situação inválida.");
        }

        if (!erros.isEmpty()) {
            log.warn("validacao de conta recusada: {}", erros.keySet());
            throw new DadosInvalidosException(erros);
        }
    }
}
