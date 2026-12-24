package com.chaveiro.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.chaveiro.database.ConnectionFactory;
import com.chaveiro.database.DatabaseInitializer;
import com.chaveiro.model.Conta;
import com.chaveiro.model.Empresa;
import com.chaveiro.repository.ContaRepository;
import com.chaveiro.repository.EmpresaRepository;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regras das contas a pagar sobre SQLite real (banco de teste isolado em tmp).
 */
class ContaServiceTest {

    @TempDir
    Path pastaTemporaria;

    private ContaService service;
    private long idEmpresa;

    @BeforeEach
    void preparar() throws Exception {
        ConnectionFactory conexao = new ConnectionFactory(pastaTemporaria.resolve("contas_teste.db").toString());
        new DatabaseInitializer(conexao).inicializar();
        service = new ContaService(new ContaRepository(conexao));
        idEmpresa = new EmpresaRepository(conexao).inserir(
                new Empresa(null, null, "Auto Posto Central", null, null, null, List.of())).id();
    }

    /** Conta sem empresa emissora (a empresa so pelo nome digitado). */
    private Conta contaSoNome(String nomeEmpresa, String valor, String vencimento, String doc) {
        return new Conta(null, nomeEmpresa, null, null, "Balcão 01", "PJ", "boleto",
                "Aluguel", doc, new BigDecimal(valor), LocalDate.parse(vencimento), false, null, true, null, "PENDENTE");
    }

    private Conta conta(String nomeEmpresa, String valor, String vencimento, String doc) {
        return new Conta(null, nomeEmpresa, idEmpresa, null, "Balcão 01", "PJ", "boleto",
                "Aluguel", doc, new BigDecimal(valor), LocalDate.parse(vencimento), false, null, true, null, "PENDENTE");
    }

    @Test
    void deveCadastrarContaValidaComStatusPendente() {
        Conta criada = service.cadastrar(conta("Enel Distribuição", "123.45", "2026-12-10", "NF-1"), null, false);

        assertThat(criada.id()).isNotNull();
        assertThat(criada.status()).isEqualTo("PENDENTE");
        assertThat(criada.nomeEmpresa()).isEqualTo("ENEL DISTRIBUIÇÃO");
        assertThat(criada.valor()).isEqualByComparingTo("123.45");
        assertThat(criada.tipoPessoa()).isEqualTo("PJ");
    }

    @Test
    void devePreservarPrecisaoMonetariaDeCentavos() {
        Conta criada = service.cadastrar(conta("Enel Distribuição", "0.01", "2026-12-10", null), null, false);

        assertThat(service.buscarPorId(criada.id()).valor()).isEqualByComparingTo("0.01");
    }

    @Test
    void deveRecusarValorZeroNegativoOuComTresCasas() {
        assertThatThrownBy(() -> service.cadastrar(conta("Enel", "0.00", "2026-12-10", null), null, false))
                .isInstanceOf(DadosInvalidosException.class);
        assertThatThrownBy(() -> service.cadastrar(conta("Enel", "-1.00", "2026-12-10", null), null, false))
                .isInstanceOf(DadosInvalidosException.class);
        assertThatThrownBy(() -> service.cadastrar(conta("Enel", "1.234", "2026-12-10", null), null, false))
                .isInstanceOf(DadosInvalidosException.class);
    }

    @Test
    void deveRecusarContaSemVencimentoSemNomeOuSemPagador() {
        assertThatThrownBy(() -> service.cadastrar(
                new Conta(null, "Enel", idEmpresa, null, "Balcão", "PJ", "boleto", null, null,
                        new BigDecimal("10.00"), null, false, null, true, null, "PENDENTE"), null, false))
                .isInstanceOf(DadosInvalidosException.class);
        assertThatThrownBy(() -> service.cadastrar(
                new Conta(null, "", idEmpresa, null, "Balcão", "PJ", "boleto", null, null,
                        new BigDecimal("10.00"), LocalDate.parse("2026-12-10"), false, null, true, null, "PENDENTE"), null, false))
                .isInstanceOf(DadosInvalidosException.class);
        assertThatThrownBy(() -> service.cadastrar(
                new Conta(null, "Enel", idEmpresa, null, "", "PJ", "boleto", null, null,
                        new BigDecimal("10.00"), LocalDate.parse("2026-12-10"), false, null, true, null, "PENDENTE"), null, false))
                .isInstanceOf(DadosInvalidosException.class);
    }

    @Test
    void deveRecusarFormaPagamentoOuTipoPessoaInvalidos() {
        assertThatThrownBy(() -> service.cadastrar(
                new Conta(null, "Enel", idEmpresa, null, "Balcão", "PJ", "cheque", null, null,
                        new BigDecimal("10.00"), LocalDate.parse("2026-12-10"), false, null, true, null, "PENDENTE"), null, false))
                .isInstanceOf(DadosInvalidosException.class);
        assertThatThrownBy(() -> service.cadastrar(
                new Conta(null, "Enel", idEmpresa, null, "Balcão", "XX", "boleto", null, null,
                        new BigDecimal("10.00"), LocalDate.parse("2026-12-10"), false, null, true, null, "PENDENTE"), null, false))
                .isInstanceOf(DadosInvalidosException.class);
    }

    @Test
    void deveValidarAnexoPdf() {
        byte[] naoPdf = "conteudo qualquer".getBytes();
        assertThatThrownBy(() -> service.cadastrar(conta("Enel", "10.00", "2026-12-10", null), naoPdf, false))
                .isInstanceOf(DadosInvalidosException.class);

        byte[] pdfValido = "%PDF-1.4 teste".getBytes();
        Conta criada = service.cadastrar(conta("Enel", "10.00", "2026-12-10", "ANEXO-1"), pdfValido, false);
        assertThat(criada.anexoNome()).isEqualTo("nota-fiscal.pdf");
        assertThat(service.buscarAnexoPdf(criada.id())).isEqualTo(pdfValido);
    }

    // ---------- duplicidade: regra de mercado (fornecedor + valor/documento + data), 2026-12-24 ----------

    @Test
    void casoDaLojaMesmaEmpresaMesmoValorOutroMesNaoEDuplicata() {
        // boleto de 15/1 ja cadastrado; o de 15/2 (mesma empresa, mesmo valor, mesmo documento) e OUTRA conta
        service.cadastrar(conta("Stam", "1056.49", "2027-01-15", "NF 123"), null, false);

        Conta fevereiro = service.cadastrar(conta("Stam", "1056.49", "2027-02-15", "NF 123"), null, false);
        assertThat(fevereiro.id()).isNotNull();
    }

    @Test
    void mesmaEmpresaMesmoValorMesmaDataEDuplicata() {
        service.cadastrar(contaSoNome("Stam Ltda.", "1056.49", "2027-01-15", null), null, false);

        // "STAM" = "Stam Ltda." (sem acento/pontuacao/LTDA); vencimento a ate 3 dias
        assertThatThrownBy(() -> service.cadastrar(contaSoNome("STAM", "1056.49", "2027-01-17", null), null, false))
                .isInstanceOf(PossivelDuplicataException.class);
    }

    @Test
    void mesmaEmpresaMesmoDocumentoValorCorrigidoEDuplicata() {
        service.cadastrar(conta("Auto Posto Central", "200.00", "2027-03-10", "DOC-77"), null, false);

        // mesma nota digitada de novo com o valor errado: o documento entrega
        assertThatThrownBy(() -> service.cadastrar(conta("Auto Posto Central", "250.00", "2027-03-10", "doc 77"), null, false))
                .isInstanceOf(PossivelDuplicataException.class);
    }

    @Test
    void mesmoDocumentoEValorComNomeDiferenteEDuplicata() {
        service.cadastrar(conta("Auto Posto Central", "300.00", "2027-04-10", "8899"), null, false);

        assertThatThrownBy(() -> service.cadastrar(contaSoNome("Posto Central", "300.00", "2027-04-11", "8899"), null, false))
                .isInstanceOf(PossivelDuplicataException.class);
    }

    @Test
    void naoEDuplicata() {
        service.cadastrar(conta("Auto Posto Central", "200.00", "2027-05-10", "A1"), null, false);

        // mesma empresa e data, VALOR e documento diferentes: outro boleto
        assertThat(service.cadastrar(conta("Auto Posto Central", "555.55", "2027-05-10", "B2"), null, false).id()).isNotNull();
        // mesma empresa e valor, 4 dias depois: outro boleto
        assertThat(service.cadastrar(conta("Auto Posto Central", "200.00", "2027-05-14", null), null, false).id()).isNotNull();
        // nome so PARECIDO (um contem o outro), sem o mesmo cadastro: nao e a mesma empresa
        service.cadastrar(contaSoNome("Posto Sul", "300.00", "2027-06-10", null), null, false);
        assertThat(service.cadastrar(contaSoNome("Posto Sul Norte", "300.00", "2027-06-10", null), null, false).id()).isNotNull();
        // outra empresa, mesma data e valor
        assertThat(service.cadastrar(contaSoNome("Padaria Nova Aurora", "300.00", "2027-06-10", null), null, false).id()).isNotNull();
    }

    @Test
    void chaveDaEmpresaPadronizaONome() {
        assertThat(ContaService.chaveEmpresa("Stam Ltda.")).isEqualTo(ContaService.chaveEmpresa("STAM"));
        assertThat(ContaService.chaveEmpresa("Silca do Brasil S/A")).isEqualTo("SILCA DO BRASIL");
        assertThat(ContaService.chaveEmpresa("Enel  Distribuição")).isEqualTo("ENEL DISTRIBUICAO");
    }

    @Test
    void deveInserirMesmoComDuplicataQuandoForcar() {
        service.cadastrar(conta("Auto Posto Central", "100.00", "2026-12-10", "DOC-1"), null, false);

        Conta forcada = service.cadastrar(conta("Auto Posto Central", "100.00", "2026-12-10", "DOC-1"), null, true);
        assertThat(forcada.id()).isNotNull();
    }

    @Test
    void deveListarPorStatusAtualizarExcluirEPreservarAnexo() {
        byte[] pdf = "%PDF-1.4 original".getBytes();
        Conta criada = service.cadastrar(conta("Auto Posto Central", "10.00", "2026-12-10", "X"), pdf, false);

        assertThat(service.listar("PENDENTE")).hasSize(1);
        assertThat(service.listar("PAGO")).isEmpty();

        Conta editada = service.atualizar(criada.id(),
                conta("Auto Posto Central", "20.00", "2026-12-20", "X-EDITADO"), null);
        assertThat(editada.valor()).isEqualByComparingTo("20.00");
        assertThat(service.buscarPorId(criada.id()).numeroDocumento()).isEqualTo("X-EDITADO");
        assertThat(service.buscarAnexoPdf(criada.id())).isEqualTo(pdf);

        byte[] pdfNovo = "%PDF-1.4 novo".getBytes();
        service.atualizar(criada.id(), conta("Auto Posto Central", "20.00", "2026-12-20", "X-EDITADO"), pdfNovo);
        assertThat(service.buscarAnexoPdf(criada.id())).isEqualTo(pdfNovo);

        service.excluir(criada.id());
        assertThat(service.listar(null)).isEmpty();
    }

    @Test
    void deveRecusarAtualizacaoInexistente() {
        assertThatThrownBy(() -> service.atualizar(999, conta("Enel", "10.00", "2026-12-10", null), null))
                .isInstanceOf(RecursoNaoEncontradoException.class);
    }
}
